import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { once } from 'node:events';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { frame } from '../launcher/frames.mjs';
import { manifest, profiles, browsers, modes, host } from '../manifests/generate.mjs';

const posix = process.platform !== 'win32';
const root = fileURLToPath(new URL('../', import.meta.url));
const launcher = path.join(root, 'launcher/passvault-native-host');
const installer = path.join(root, 'installer/install.mjs');
const unix = (name, fn) => test(name, {skip: !posix, timeout:8000}, fn);

async function folder(t) {
    const dir = await fs.mkdtemp(path.join(await fs.realpath(os.tmpdir()), 'pv-'));
    t.after(() => fs.rm(dir, {recursive:true, force:true}));
    return dir;
}
async function broker(t, dir, handle = s => s.pipe(s)) {
    const server = net.createServer(handle);
    const sock = path.join(dir, 'broker.sock');
    server.listen(sock);
    await once(server, 'listening');
    await fs.chmod(sock, 0o600);
    t.after(() => server.close());
}
function launch(t, dir, args = []) {
    const child = spawn(launcher, args, {env:{...process.env, PASSVAULT_SOCKET_DIR:dir}});
    t.after(() => child.kill());
    const output = [], errors = [];
    child.stdout.on('data', b => output.push(b));
    child.stderr.on('data', b => errors.push(b));
    const result = once(child, 'close').then(([code]) => {
        assert.equal(Buffer.concat(errors).toString(), '');
        assert.equal(code, 0);
        return Buffer.concat(output);
    });
    return {child, result};
}

unix('fragmented, pipelined and broker-initiated frames preserve exact bytes', async t => {
    const dir = await folder(t);
    const greeting = frame('{"event":"hello"}');
    await broker(t, dir, s => { s.write(greeting); s.pipe(s); });
    const {child, result} = launch(t, dir);
    const first = frame(' { "nested": [{"a":1},{"a":2}], "quoted":"\\"}:" } ');
    const rest = Buffer.concat(Array.from({length:24}, (_, i) => frame(JSON.stringify({i}))));
    child.stdin.write(first.subarray(0, 2));
    await once(child.stdout, 'data');
    child.stdin.write(first.subarray(2));
    await once(child.stdout, 'data');
    child.stdin.end(rest);
    assert.deepEqual(await result, Buffer.concat([greeting, first, rest]));
});

function header(size) {
    const buf = Buffer.alloc(4);
    new DataView(buf.buffer, buf.byteOffset).setUint32(0, size, os.endianness() === 'LE');
    return buf;
}
for (const [name, input, error] of [
    ['oversized header alone', header(0xffffffff), 'invalid_length'],
    ['one over limit', header(65537), 'invalid_length'],
    ['zero length', header(0), 'invalid_length'],
    ['partial prefix', Buffer.alloc(3), 'truncated_frame'],
    ['partial body', frame('{}').subarray(0, 5), 'truncated_frame'],
    ['bad JSON', frame('{'), 'invalid_json'],
    ['non-object', frame('true'), 'invalid_json'],
    ['malformed UTF-8', frame(Buffer.from([123,34,255,34,58,49,125])), 'invalid_json'],
    ['escaped duplicate key', frame('{"a":1,"\\u0061":2}'), 'duplicate_key']
]) unix(name, async t => {
    const dir = await folder(t);
    await broker(t, dir);
    const {child, result} = launch(t, dir);
    if (name.includes('oversized')) child.stdin.write(input);
    else child.stdin.end(input);
    assert.deepEqual(await result, frame(JSON.stringify({error})));
});

unix('maximum size frame accepted', async t => {
    const dir = await folder(t);
    await broker(t, dir);
    const packet = frame('{}' + ' '.repeat(65534));
    const {child, result} = launch(t, dir);
    child.stdin.end(packet);
    assert.deepEqual(await result, packet);
});
unix('broker malformed frame closes open browser input', async t => {
    const dir = await folder(t);
    await broker(t, dir, s => s.end(frame('[]')));
    const {result} = launch(t, dir);
    assert.deepEqual(await result, frame('{"error":"invalid_json"}'));
});

for (const type of ['absent', 'world writable', 'symlink directory', 'symlink socket', 'open socket', 'bad origin']) unix(type, async t => {
    const dir = await folder(t);
    let selected = dir;
    if (type === 'world writable') await fs.chmod(dir, 0o777);
    if (type === 'symlink directory') {
        selected = path.join(dir, 'alias');
        await fs.symlink(dir, selected);
    }
    if (type === 'symlink socket') await fs.symlink(dir, path.join(dir, 'broker.sock'));
    if (type === 'open socket') {
        await broker(t, dir);
        await fs.chmod(path.join(dir, 'broker.sock'), 0o666);
    }
    const {result} = launch(t, selected, type === 'bad origin' ? ['foreign@example.org'] : []);
    const code = type === 'absent' ? 'desktop_not_running' : type === 'bad origin' ? 'invalid_origin' : 'insecure_endpoint';
    assert.deepEqual(await result, frame(JSON.stringify({error:code})));
});

const config = structuredClone(profiles);
for (const [i, mode] of modes.entries()) for (const [j, browser] of ['chrome','edge'].entries())
    config[mode][browser] = String.fromCharCode(97 + i*2 + j).repeat(32);
for (const browser of browsers) for (const mode of modes) test(browser + ' ' + mode + ' manifest', () => {
    const result = manifest(browser, mode, launcher, config);
    const firefox = browser === 'firefox';
    assert.deepEqual(result, {
        name:host, description:'PassVault desktop bridge (' + browser + ')', type:'stdio', path:launcher,
        [firefox ? 'allowed_extensions' : 'allowed_origins']: [firefox ? config[mode][browser] : 'chrome-extension://' + config[mode][browser] + '/']
    });
});
test('overlapping profiles rejected', () => {
    const mixed = structuredClone(config);
    mixed.development.chrome = mixed.production.edge;
    assert.throws(() => manifest('edge', 'production', launcher, mixed), /overlap/);
});

unix('installer dry run, atomic replacement, scoped and idempotent uninstall', async t => {
    const dir = await folder(t);
    const args = [installer, '--browser', 'firefox', '--manifest-dir', dir];
    function run(...extra) {
        const r = spawnSync(process.execPath, [...args, ...extra], {encoding:'utf8'});
        assert.equal(r.status, 0, r.stderr);
    }
    run('--dry-run');
    assert.deepEqual(await fs.readdir(dir), []);
    run();
    const sub = path.join(dir, 'firefox');
    const target = path.join(sub, host + '.json');
    const old = await fs.open(target, 'r');
    try {
        run('--mode', 'development');
        assert.notEqual((await old.stat()).ino, (await fs.stat(target)).ino);
        assert.match(await old.readFile('utf8'), /passvault@passvault.app/);
    } finally { await old.close(); }
    assert.equal((await fs.stat(target)).mode & 0o777, 0o600);
    assert.deepEqual(JSON.parse(await fs.readFile(target)).allowed_extensions, [profiles.development.firefox]);
    assert.deepEqual(await fs.readdir(sub), [host + '.json']);
    await fs.writeFile(path.join(sub, 'foreign.json'), '{}');
    run('--uninstall');
    run('--uninstall');
    assert.deepEqual(await fs.readdir(sub), ['foreign.json']);
    await fs.writeFile(target, '{}');
    assert.equal(spawnSync(process.execPath, [...args, '--uninstall']).status, 1);
    assert.equal(await fs.readFile(target, 'utf8'), '{}');
});

unix('installer refuses writable launcher or parent without writing manifests', async t => {
    const dir = await folder(t);
    const copy = path.join(dir, 'package');
    for (const sub of ['launcher','installer','manifests'])
        await fs.cp(path.join(root, sub), path.join(copy, sub), {recursive:true});
    const target = path.join(dir, 'out');
    for (const item of ['launcher/passvault-native-host','launcher']) {
        const selected = path.join(copy, item);
        await fs.chmod(selected, 0o777);
        const result = spawnSync(process.execPath, [path.join(copy, 'installer/install.mjs'),
            '--browser', 'firefox', '--manifest-dir', target], {encoding:'utf8'});
        assert.equal(result.status, 1);
        assert.match(result.stderr, /Unsafe permissions/);
        await assert.rejects(fs.stat(target), {code:'ENOENT'});
        await fs.chmod(selected, 0o755);
    }
});

test('partial packet times out with the browser input still open', {skip:!posix, timeout:22000}, async t => {
    const dir = await folder(t);
    await broker(t, dir);
    const {child, result} = launch(t, dir);
    child.stdin.write(header(16).subarray(0, 2));
    assert.deepEqual(await result, frame('{"error":"timeout"}'));
});
