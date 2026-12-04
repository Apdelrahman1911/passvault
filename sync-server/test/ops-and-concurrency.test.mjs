import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import net from 'node:net';
import http from 'node:http';
import { execFile, spawn } from 'node:child_process';
import { once } from 'node:events';
import { promisify } from 'node:util';
import { gunzipSync, gzipSync } from 'node:zlib';

const exec = promisify(execFile);
const ns = 'account_0123456789abcdef';
const device = 'device_0123456789abcdef';
const other = 'account_fedcba9876543210';
const hash = b => crypto.createHash('sha256').update(b).digest('hex');

async function fixture(t, overrides = {}) {
  const tmp = fs.mkdtempSync(path.resolve('.ops-test-'));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const file = path.join(tmp, 'tokens.json');
  const dir = path.join(tmp, 'data');
  const env = { ...process.env, PASSVAULT_SYNC_TOKENS_FILE: file, PASSVAULT_SYNC_TOKENS_JSON: '',
    PASSVAULT_SYNC_HOST: '127.0.0.1', PASSVAULT_SYNC_TLS_CERT_PATH: '', PASSVAULT_SYNC_TLS_KEY_PATH: '',
    PASSVAULT_SYNC_ALLOW_INSECURE_HTTP: 'true', PASSVAULT_SYNC_RATE_LIMIT_PER_MIN: '10000', ...overrides };
  const cli = async (...args) => (await exec(process.execPath, ['src/cli.js', ...args], { env })).stdout.trim();
  const token = await cli('token:create','--account',ns,'--device',device,'--scopes','read,write');
  async function boot(data = dir) {
    const probe = net.createServer();
    probe.listen(0,'127.0.0.1');
    await once(probe,'listening');
    const port = probe.address().port;
    await new Promise(resolve => probe.close(resolve));
    const proc = spawn(process.execPath,['src/index.js'],{ env: { ...env, PASSVAULT_SYNC_DATA_DIR: data, PASSVAULT_SYNC_PORT: String(port) } });
    const exit = once(proc,'exit');
    const stop = async (signal = 'SIGTERM') => { proc.kill(signal); await exit; };
    t.after(stop.bind(null,'SIGKILL'));
    await Promise.race([once(proc.stdout,'data'), exit.then(() => { throw Error('Server exited during startup'); })]);
    proc.stdout.resume();
    const url = 'http://127.0.0.1:' + port;
    const req = (suffix, method = 'GET', body, headers = {}, account = ns, bearer = token) =>
      fetch(url + '/v1/n/' + account + '/' + suffix, { method, body, headers: { Authorization: 'Bearer ' + bearer, ...headers } });
    return { url, req, stop };
  }
  return { tmp, file, dir, token, cli, boot, ...await boot() };
}

test('live CLI token creation, listing, readiness and revocation', async t => {
  const f = await fixture(t);
  const token = await f.cli('token:create','--account',ns,'--device','new-device','--scopes','read');
  assert.equal((await f.req('heads','GET',undefined,{},ns,token)).status,200);
  const list = await f.cli('token:list');
  assert.equal(JSON.parse(list)[1].device,'new-device');
  assert.ok(!list.includes(token) && !list.includes(hash(token)));
  assert.ok(!fs.readFileSync(f.file,'utf8').includes(token));
  assert.equal(fs.statSync(f.file).mode & 0o777,0o600);
  assert.equal(await f.cli('health:check','--url',f.url),'ready');
  await f.cli('token:revoke','--device','new-device');
  assert.equal((await f.req('heads','GET',undefined,{},ns,token)).status,401);
  await f.stop();
  await assert.rejects(f.cli('health:check','--url',f.url));
});

test('ten writers contend for one ETag over 24 successive rounds', async t => {
  const f = await fixture(t);
  const head = 'heads/' + device;
  let tag = (await f.req(head,'PUT','initial',{'If-None-Match':'*'})).headers.get('etag');
  for (let round = 0; round < 24; round++) {
    const bodies = Array.from({length:10},() => crypto.randomBytes(128));
    const results = await Promise.all(bodies.map(b => f.req(head,'PUT',b,{'If-Match':tag})));
    assert.equal(results.filter(r => r.status === 412).length,9);
    assert.equal(results.filter(r => r.status === 200).length,1);
    const winner = bodies[results.findIndex(r => r.status === 200)];
    const get = await f.req(head);
    tag = get.headers.get('etag');
    assert.equal(tag,'"' + hash(winner) + '"');
    assert.deepEqual(Buffer.from(await get.arrayBuffer()),winner);
  }
});

test('accounts cannot read, list or mutate another namespace', async t => {
  const f = await fixture(t);
  const b = await f.cli('token:create','--account',other,'--device',device + '2','--scopes','read,write');
  const body = crypto.randomBytes(32);
  for (const item of ['objects/' + hash(body),'heads/' + device + '2']) {
    const headers = { 'If-None-Match':'*' };
    assert.equal((await f.req(item,'PUT',body,headers,other,b)).status,201);
    assert.equal((await f.req(item,'GET',undefined,{},other)).status,403);
    assert.equal((await f.req(item,'PUT',body,headers,other)).status,403);
  }
  assert.equal((await f.req('heads','GET',undefined,{},other)).status,403);
});

test('object verification detects content damage and orphan temporary files', async t => {
  const f = await fixture(t);
  const body = crypto.randomBytes(512);
  for (const id of [hash(body),'legacy_object_0001']) {
    assert.equal((await f.req('objects/' + id,'PUT',body)).status,201);
    const file = path.join(f.dir,'namespaces',ns,'objects',id + '.bin');
    const damaged = Buffer.from(body);
    damaged[0] ^= 1;
    fs.writeFileSync(file,damaged);
    await assert.rejects(f.cli('storage:verify','--data-dir',f.dir),/digest mismatch/);
    fs.writeFileSync(file,body);
  }
  await f.cli('storage:verify','--data-dir',f.dir);
  fs.writeFileSync(path.join(f.dir,'namespaces',ns,'objects','interrupted.tmp'),'');
  await assert.rejects(f.cli('storage:verify','--data-dir',f.dir),/interrupted.tmp/);
});

test('live backup restores every ciphertext and ETag and rejects a damaged manifest', async t => {
  const f = await fixture(t);
  const body = crypto.randomBytes(100000);
  const archive = path.join(f.tmp,'backup.tar.gz');
  const dest = path.join(f.tmp,'restored');
  const paths = ['heads/' + device,'objects/' + hash(body),'objects/opaque_object_0001'];
  for (const route of paths) assert.equal((await f.req(route,'PUT',body,{'If-None-Match':'*'})).status,201);
  await f.cli('backup:create','--data-dir',f.dir,'--out',archive);
  await f.cli('backup:restore','--archive',archive,'--data-dir',dest);
  const restored = await f.boot(dest);
  for (const route of paths) {
    const get = await restored.req(route);
    assert.equal(get.headers.get('etag'),'"' + hash(body) + '"');
    assert.deepEqual(Buffer.from(await get.arrayBuffer()),body);
  }
  const tar = gunzipSync(fs.readFileSync(archive));
  tar[512] ^= 1;
  fs.writeFileSync(archive,gzipSync(tar));
  await assert.rejects(f.cli('backup:restore','--archive',archive,'--data-dir',dest + '-bad'),/digest/);
  assert.ok(!fs.existsSync(dest + '-bad'));
});

test('abrupt process death during an incomplete PUT preserves the acknowledged head', async t => {
  const f = await fixture(t);
  const route = 'heads/' + device;
  const body = crypto.randomBytes(60);
  const tag = (await f.req(route,'PUT',body,{'If-None-Match':'*'})).headers.get('etag');
  const socket = net.connect(Number(new URL(f.url).port),'127.0.0.1');
  socket.on('error', () => {});
  await once(socket,'connect');
  await new Promise(resolve => socket.write([
    'PUT /v1/n/' + ns + '/' + route + ' HTTP/1.1','Host: localhost','Authorization: Bearer ' + f.token,
    'If-Match: ' + tag,'Content-Length: 32768','','partial body',
  ].join('\r\n'),resolve));
  await f.stop('SIGKILL');
  socket.destroy();
  const reopened = await f.boot();
  const get = await reopened.req(route);
  assert.equal(get.headers.get('etag'),tag);
  assert.deepEqual(Buffer.from(await get.arrayBuffer()),body);
});

test('opaque payloads need no plaintext fields; invalid IDs rejected on each route', async t => {
  const f = await fixture(t);
  const cipher = crypto.createCipheriv('aes-256-gcm',crypto.randomBytes(32),crypto.randomBytes(12));
  const body = Buffer.concat([cipher.update('private login title'),cipher.final(),cipher.getAuthTag()]);
  for (const [route, filename] of [['heads/' + device,'heads/' + device + '.head'],['objects/' + hash(body),'objects/' + hash(body) + '.bin']]) {
    assert.equal((await f.req(route,'PUT',body,{'If-None-Match':'*'})).status,201);
    assert.deepEqual(fs.readFileSync(path.join(f.dir,'namespaces',ns,filename)),body);
  }
  for (const bad of ['short','a'.repeat(129),'..%2Fescape','%ZZ']) {
    for (const route of ['heads','heads/' + device,'objects/' + hash(body)]) {
      assert.ok([400,403,404].includes((await f.req(route,'GET',undefined,{},bad)).status));
    }
    for (const prefix of ['heads/','objects/']) {
      for (const method of ['GET','PUT']) assert.equal((await f.req(prefix + bad,method,undefined,{'If-None-Match':'*'})).status,400);
    }
  }
});

test('namespace entry cap includes tiny objects and heads', async t => {
  const f = await fixture(t, { PASSVAULT_SYNC_MAX_OBJECTS_PER_NAMESPACE: '2' });
  const object = 'objects/' + hash('a');
  const head = 'heads/' + device;
  assert.equal((await f.req(object, 'PUT', 'a')).status, 201);
  const created = await f.req(head, 'PUT', 'b', { 'If-None-Match': '*' });
  assert.equal(created.status, 201);
  assert.equal((await f.req('objects/' + hash('c'), 'PUT', 'c')).status, 507);
  const second = await f.cli('token:create', '--account', ns, '--device', device + '2', '--scopes', 'read,write');
  assert.equal((await f.req(head + '2', 'PUT', 'd', { 'If-None-Match': '*' }, ns, second)).status, 507);
  assert.equal((await f.req(object, 'PUT', 'a')).status, 200);
  assert.equal((await f.req(head, 'PUT', 'c', { 'If-Match': created.headers.get('etag') })).status, 200);
});

function expectUpload(f, route, size, { account = ns, token = f.token, headers = {} } = {}) {
  const req = http.request(f.url + '/v1/n/' + account + '/' + route, {
    method: 'PUT',
    headers: {
      Authorization: 'Bearer ' + token,
      Expect: '100-continue',
      ...(size === null ? { 'Transfer-Encoding': 'chunked' } : { 'Content-Length': size }),
      ...headers,
    },
  });
  const response = new Promise(resolve => {
    req.on('error', () => resolve(0));
    req.on('response', res => {
      const status = res.statusCode;
      res.resume();
      res.on('end', () => resolve(status));
    });
  });
  const admission = Promise.race([once(req, 'continue').then(() => 100, () => 0), response]);
  req.flushHeaders();
  return { req, admission, response };
}

async function until(check) {
  for (let i = 0; i < 100; i++) {
    if (check()) return;
    await new Promise(resolve => setTimeout(resolve, 10));
  }
  assert.fail('Timed out waiting for filesystem state');
}

test('device and shared heads enforce separate scopes and recheck revocation before publication', async t => {
  const f = await fixture(t);
  const shared = 'passvault_shared_head_v1';
  const firstId = 'device-a';
  const secondId = 'device-b';
  const first = await f.cli('token:create', '--account', ns, '--device', firstId, '--scopes', 'read,write');
  const second = await f.cli('token:create', '--account', ns, '--device', secondId,
    '--scopes', 'read,write,write:shared-head');
  const condition = { 'If-None-Match': '*' };
  assert.equal((await f.req('heads/' + firstId, 'PUT', 'own head', condition, ns, first)).status, 201);
  const otherHead = await f.req('heads/' + secondId, 'PUT', 'other head', condition, ns, second);
  assert.equal(otherHead.status, 201);
  assert.equal((await f.req('heads/' + secondId, 'PUT', 'ignored', { 'If-Match': otherHead.headers.get('etag') }, ns, first)).status, 403);
  assert.equal((await f.req('heads/' + shared, 'PUT', 'ignored', condition)).status, 403);

  // Upgrade from an existing raw shared head, retaining its original HTTP ETag.
  const file = path.join(f.dir, 'namespaces', ns, 'heads', shared + '.head');
  fs.writeFileSync(file, 'legacy');
  assert.equal((await f.req('heads/' + shared)).headers.get('etag'), '"' + hash('legacy') + '"');
  const published = await f.req('heads/' + shared, 'PUT', 'published', {
    'If-Match': '"' + hash('legacy') + '"',
    'X-Writer-Principal': device,
  }, ns, second);
  assert.equal(published.status, 200);
  const listing = await (await f.req('heads')).json();
  assert.equal(listing.heads.find(h => h.deviceId === shared).writerPrincipalId, secondId);

  const pending = expectUpload(f, 'heads/' + shared, 4, {
    token: second,
    headers: { 'If-Match': published.headers.get('etag') },
  });
  assert.equal(await pending.admission, 100);
  await f.cli('token:revoke', '--device', secondId);
  pending.req.end('late');
  assert.equal(await pending.response, 401);
  assert.equal(await (await f.req('heads/' + shared)).text(), 'published');
  assert.equal((await f.req('heads/' + secondId, 'PUT', 'ignored', condition, ns, second)).status, 401);

  const archive = path.join(f.tmp, 'authored.tar.gz');
  const restoredDir = path.join(f.tmp, 'authored-restored');
  await f.cli('backup:create', '--data-dir', f.dir, '--out', archive);
  await f.cli('backup:restore', '--archive', archive, '--data-dir', restoredDir);
  const restored = await f.boot(restoredDir);
  const restoredListing = await (await restored.req('heads')).json();
  assert.deepEqual(restoredListing, listing);
  assert.equal(await (await restored.req('heads/' + firstId)).text(), 'own head');
});

test('global bytes and count, tenant bytes, chunked bounds and abort cleanup are enforced before publication', async t => {
  const f = await fixture(t, {
    PASSVAULT_SYNC_MAX_OBJECT_BYTES: '2097152',
    PASSVAULT_SYNC_MAX_CONCURRENT_UPLOAD_BYTES: '3145728',
    PASSVAULT_SYNC_MAX_TENANT_UPLOAD_BYTES: '2097152',
    PASSVAULT_SYNC_MAX_IN_FLIGHT_UPLOADS: '2',
  });
  const second = await f.cli('token:create', '--account', other, '--device', device + '2', '--scopes', 'read,write');
  const route = 'objects/upload_fixture_01';
  const cap = 2 * 1024 ** 2;
  const pending = expectUpload(f, route, cap);
  t.after(() => pending.req.destroy());
  assert.equal(await pending.admission, 100);
  const objects = path.join(f.dir, 'namespaces', ns, 'objects');
  const stage = () => fs.existsSync(objects) && fs.readdirSync(objects).find(name => name.endsWith('.tmp'));
  pending.req.write(Buffer.alloc(512 * 1024, 7));
  await until(() => {
    const name = stage();
    return name && fs.statSync(path.join(objects, name)).size === 512 * 1024;
  });
  assert.equal((await f.req(route)).status, 404);
  assert.equal(await expectUpload(f, route, 1).admission, 429);
  assert.equal(await expectUpload(f, route, cap, { account: other, token: second }).admission, 503);
  assert.equal(await expectUpload(f, route, cap + 1).admission, 413);

  const isolated = expectUpload(f, route, 2, { account: other, token: second });
  t.after(() => isolated.req.destroy());
  assert.equal(await isolated.admission, 100);
  assert.equal(await expectUpload(f, route, 1, { account: other, token: second }).admission, 503);
  isolated.req.end('ok');
  assert.equal(await isolated.response, 201);

  pending.req.destroy();
  assert.equal(await pending.response, 0);
  await until(() => !stage());
  const chunked = expectUpload(f, route, null);
  assert.equal(await chunked.admission, 100);
  chunked.req.end(Buffer.alloc(cap + 1));
  assert.equal(await chunked.response, 413);
  assert.equal(stage(), undefined);
  assert.equal((await f.req(route, 'PUT', 'complete')).status, 201);
});

test('a stalled upload releases reserved capacity at its deadline', async t => {
  const f = await fixture(t, {
    PASSVAULT_SYNC_MAX_IN_FLIGHT_UPLOADS: '1',
    PASSVAULT_SYNC_UPLOAD_TIMEOUT_MS: '500',
  });
  const route = 'objects/upload_fixture_01';
  const pending = expectUpload(f, route, 1000);
  t.after(() => pending.req.destroy());
  assert.equal(await pending.admission, 100);
  assert.equal(await pending.response, 0);
  const next = expectUpload(f, route, 4);
  assert.equal(await next.admission, 100);
  next.req.end('done');
  assert.equal(await next.response, 201);
});

test('readiness detects an unwritable storage path while liveness stays healthy', async t => {
  const f = await fixture(t);
  assert.equal((await fetch(f.url + '/readyz')).status, 200);
  fs.renameSync(f.dir, f.dir + '.offline');
  fs.writeFileSync(f.dir, '');
  assert.equal((await fetch(f.url + '/healthz')).status, 200);
  assert.equal((await fetch(f.url + '/readyz')).status, 503);
});
