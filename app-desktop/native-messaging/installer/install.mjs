import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { randomUUID } from 'node:crypto';
import { parseArgs } from 'node:util';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';
import { protectedAncestors } from '../launcher/permissions.mjs';
import { browsers, host, manifest, modes } from '../manifests/generate.mjs';

const windows = process.platform === 'win32';
const vendors = {chrome: 'Google/Chrome', edge: 'Microsoft Edge', firefox: 'Mozilla'};
const root = fileURLToPath(new URL('../', import.meta.url));
const launcher = path.join(root, 'launcher', 'passvault-native-host' + (windows ? '.cmd' : ''));

function directory(browser, custom) {
    if (custom) return path.resolve(custom, browser);
    if (windows) return path.join(process.env.LOCALAPPDATA, 'PassVault', 'NativeMessagingHosts', browser);
    if (process.platform === 'darwin') return path.join(os.homedir(), 'Library/Application Support', vendors[browser], 'NativeMessagingHosts');
    if (browser === 'firefox') return path.join(os.homedir(), '.mozilla/native-messaging-hosts');
    return path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), '.config'),
        browser === 'chrome' ? 'google-chrome' : 'microsoft-edge', 'NativeMessagingHosts');
}

function protect(file, folder) {
    const st = fs.lstatSync(file);
    if (!(folder ? st.isDirectory() : st.isFile())) throw Error('Unexpected file type: ' + file);
    if (!windows && (!protectedAncestors(file) || (st.mode & 0o022) || ![0, process.getuid()].includes(st.uid))) throw Error('Unsafe permissions: ' + file);
    if (fs.realpathSync(file) !== path.resolve(file)) throw Error('Unexpected symlink: ' + file);
    if (windows) powershell('check-acl', file);
}

function powershell(action, target, browser) {
    return execFileSync(path.join(process.env.SystemRoot, 'System32/WindowsPowerShell/v1.0/powershell.exe'),
        ['-NoProfile', '-NonInteractive', '-File', path.join(root, 'installer/windows.ps1'), action, target, browser || 'chrome'],
        {encoding:'utf8', timeout:15000}).trim();
}

function run() {
    const {values} = parseArgs({options: {
        browser: {type:'string', default:'all'}, mode: {type:'string', default:'production'},
        uninstall: {type:'boolean'}, 'dry-run': {type:'boolean'}, 'manifest-dir': {type:'string'}
    }});
    if (!modes.includes(values.mode) || ![...browsers, 'all'].includes(values.browser)) throw Error('Invalid browser or mode');
    if (!values.uninstall) {
        for (const sub of ['launcher', 'manifests']) {
            const folder = path.join(root, sub);
            protect(folder, true);
            for (const name of fs.readdirSync(folder)) protect(path.join(folder, name), false);
        }
        protect(path.resolve(root), true);
        fs.accessSync(launcher, windows ? fs.constants.F_OK : fs.constants.X_OK);
    }
    const plans = (values.browser === 'all' ? browsers : [values.browser]).map(browser => {
        const dir = directory(browser, values['manifest-dir']);
        const target = path.join(dir, host + '.json');
        const registration = windows && !values['manifest-dir'];
        let ancestor = dir;
        while (!fs.lstatSync(ancestor, {throwIfNoEntry:false})) ancestor = path.dirname(ancestor);
        // A newly created directory must also inherit a protected location.
        protect(ancestor, true);
        const exists = !!fs.lstatSync(target, {throwIfNoEntry:false});
        if (exists) {
            protect(target, false);
            const old = JSON.parse(fs.readFileSync(target, 'utf8'));
            if (old.name !== host || old.path !== launcher || old.type !== 'stdio' ||
                old.description !== 'PassVault desktop bridge (' + browser + ')') throw Error('Foreign manifest: ' + target);
        }
        if (registration) powershell('check-registry', target, browser);
        const data = values.uninstall ? null : manifest(browser, values.mode, launcher);
        return {dir, target, data, exists, browser, registration};
    });
    for (const {dir, target, data, exists, browser, registration} of plans) {
        console.log((values.uninstall ? 'Unregister ' : 'Register ') + target);
        if (values['dry-run']) continue;
        if (values.uninstall) {
            if (registration) powershell('remove', target, browser);
            if (exists) fs.unlinkSync(target);
            continue;
        }
        fs.mkdirSync(dir, {recursive:true, mode:0o700});
        protect(dir, true);
        const temp = path.join(dir, '.' + randomUUID() + '.tmp');
        const fd = fs.openSync(temp, 'wx', 0o600);
        try {
            try {
                fs.writeFileSync(fd, JSON.stringify(data, null, 2) + '\n');
                fs.fsyncSync(fd);
            } finally { fs.closeSync(fd); }
            fs.renameSync(temp, target);
        } finally { fs.rmSync(temp, {force:true}); }
        if (registration) powershell('register', target, browser);
    }
}
try { run(); } catch (err) { console.error(err.message); process.exitCode = 1; }
