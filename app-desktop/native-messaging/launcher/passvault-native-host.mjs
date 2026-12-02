import net from 'node:net';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { frame, FrameError, pump } from './frames.mjs';
import { protectedAncestors } from './permissions.mjs';
import { validCaller } from '../manifests/generate.mjs';

async function endpoint() {
    if (process.platform === 'win32') {
        const tool = path.join(process.env.SystemRoot, 'System32', 'whoami.exe');
        const csv = execFileSync(tool, ['/user', '/fo', 'csv', '/nh'], {encoding:'utf8', timeout:5000});
        const sid = /,"(S-1-(?:\d+-)*\d+)"\s*$/.exec(csv)?.[1];
        if (!sid) throw new FrameError('insecure_endpoint');
        return '\\\\.\\pipe\\passvault-native-messaging-' + sid;
    }
    const dir = process.env.PASSVAULT_SOCKET_DIR || path.join(os.homedir(), '.passvault', 'native-messaging');
    if (!path.isAbsolute(dir) || await fs.realpath(dir) !== dir || !protectedAncestors(dir)) throw new FrameError('insecure_endpoint');
    const socket = path.join(dir, 'broker.sock');
    for (const [file, folder] of [[dir, true], [socket, false]]) {
        const stat = await fs.lstat(file);
        if (stat.uid !== process.getuid() || (stat.mode & 0o7777) !== (folder ? 0o700 : 0o600) ||
            !(folder ? stat.isDirectory() : stat.isSocket())) throw new FrameError('insecure_endpoint');
    }
    return socket;
}

let socket;
let done = false;
async function finish(error) {
    if (done) return;
    done = true;
    process.stdin.destroy();
    socket?.destroy();
    if (error) {
        const code = error instanceof FrameError ? error.message :
            ['ENOENT', 'ECONNREFUSED'].includes(error.code) ? 'desktop_not_running' : 'relay_failed';
        const timer = setTimeout(() => process.exit(1), 1000);
        process.stdout.write(frame(JSON.stringify({error: code})), () => {
            clearTimeout(timer);
            process.exit(0);
        });
    } else process.exit(0);
}

function deadline() {
    let timer;
    return {
        start() { timer = setTimeout(() => finish(new FrameError('timeout')), 15000); },
        stop() { clearTimeout(timer); }
    };
}

process.stdout.on('error', () => process.exit(0));
try {
    if (!validCaller(process.argv.slice(2))) throw new FrameError('invalid_origin');
    socket = net.createConnection({path: await endpoint(), allowHalfOpen: true});
    const connect = deadline();
    connect.start();
    try { await once(socket, 'connect'); } finally { connect.stop(); }
    const drain = deadline();
    pump(process.stdin, socket, deadline()).then(() => {
        socket.end();
        drain.start();
    }).catch(finish);
    await pump(socket, process.stdout, deadline());
    drain.stop();
    await finish();
} catch (err) { await finish(err); }
