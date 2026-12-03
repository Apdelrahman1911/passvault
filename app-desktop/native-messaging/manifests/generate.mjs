import fs from 'node:fs';
import path from 'node:path';

export const host = 'com.passvault.native_messaging';
export const browsers = ['chrome', 'edge', 'firefox'];
export const modes = ['production', 'development'];
const load = name => JSON.parse(fs.readFileSync(new URL(name, import.meta.url), 'utf8'));
export const profiles = load('profiles.json');

export function identity(browser, mode, config = profiles) {
    if (!browsers.includes(browser) || !modes.includes(mode)) throw Error('Invalid profile');
    const id = config[mode][browser];
    const pattern = browser === 'firefox' ? /^[\w.-]+@[\w.-]+$/ : /^[a-p]{32}$/;
    if (typeof id !== 'string' || !pattern.test(id)) throw Error('Configure the assigned ' + mode + ' ' + browser + ' ID in profiles.json');
    const other = mode === 'production' ? 'development' : 'production';
    if (Object.values(config[other]).includes(id)) throw Error('Production and development IDs overlap');
    return browser === 'firefox' ? id : 'chrome-extension://' + id + '/';
}

export function manifest(browser, mode, launcher, config = profiles) {
    if (!path.isAbsolute(launcher)) throw Error('Absolute launcher required');
    const principal = identity(browser, mode, config);
    const result = load(browser + '.json');
    result.path = launcher;
    result[browser === 'firefox' ? 'allowed_extensions' : 'allowed_origins'] = [principal];
    return result;
}

// argv is spoofable. Noise XX and stored peer pins are enforced by the broker.
export function validCaller(args) {
    if (!args.length) return true;
    const tail = [...args];
    if (process.platform === 'win32' && /^--parent-window=\d+$/.test(tail.at(-1))) tail.pop();
    const firefox = tail.length === 2 && path.isAbsolute(tail[0]) && path.basename(tail[0]) === host + '.json';
    if (!firefox && tail.length !== 1) return false;
    return (firefox ? ['firefox'] : browsers).some(browser => modes.some(mode => {
        if (!profiles[mode][browser]) return false;
        return identity(browser, mode) === tail.at(-1);
    }));
}
