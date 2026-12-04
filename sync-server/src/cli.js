import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { parseArgs } from 'node:util';
import { TokenAuthenticator, VALID_SCOPES } from './auth.js';
import { isValidOpaqueId, writeAtomicDurable } from './storage.js';
import { backup, restore, verify } from './backup.js';

const options = {
  'token:create': ['account', 'device', 'scopes'], 'token:list': [], 'token:revoke': ['device'],
  'health:check': ['url'], 'storage:verify': ['data-dir'], 'backup:create': ['data-dir', 'out'],
  'backup:restore': ['archive', 'data-dir'],
};

function tokens(command, args) {
  const file = process.env.PASSVAULT_SYNC_TOKENS_FILE;
  if (!file || process.env.PASSVAULT_SYNC_TOKENS_JSON) throw Error('Set PASSVAULT_SYNC_TOKENS_FILE exclusively');
  const mutate = command !== 'token:list';
  if (mutate) fs.mkdirSync(file + '.lock', { mode: 0o700 });
  try {
    const records = command === 'token:create' && !fs.existsSync(file) ? [] : JSON.parse(fs.readFileSync(file, 'utf8'));
    new TokenAuthenticator(records);
    if (!mutate) {
      console.log(JSON.stringify(records.map(r => ({
        device: r.id, accounts: r.namespaces, scopes: r.scopes ?? ['read', 'write'],
        createdAt: r.createdAt ?? null, revoked: !!r.revoked,
      }))));
      return;
    }
    let token;
    if (command === 'token:create') {
      const scopes = [...new Set(args.scopes.split(','))];
      if (!isValidOpaqueId(args.account) || !/^[a-zA-Z0-9_-]{1,128}$/.test(args.device) ||
          scopes.some(s => !VALID_SCOPES.includes(s))) throw Error('Invalid account, device or scopes');
      if (records.some(r => r.id === args.device && !r.revoked)) throw Error('Device already active');
      token = crypto.randomBytes(32).toString('base64url');
      records.push({ id: args.device, namespaces: [args.account], scopes, createdAt: new Date().toISOString(),
        tokenSha256: TokenAuthenticator.hashToken(token) });
    } else {
      if (!records.some(r => r.id === args.device)) throw Error('Unknown device');
      for (const record of records) if (record.id === args.device) record.revoked = true;
    }
    writeAtomicDurable(file, JSON.stringify(records) + '\n');
    if (token) console.log(token);
  } finally {
    if (mutate) fs.rmdirSync(file + '.lock');
  }
}

try {
  const [command, ...args] = process.argv.slice(2);
  if (!Object.hasOwn(options, command)) throw Error('Commands: ' + Object.keys(options).join(', '));
  const names = options[command];
  const { values } = parseArgs({ args, options: Object.fromEntries(names.map(n => [n, { type: 'string' }])) });
  for (const name of names) if (!values[name]) throw Error('Missing --' + name);
  if (command.startsWith('token:')) tokens(command, values);
  else if (command === 'health:check') {
    for (const [route, status] of [['/healthz', 'ok'], ['/readyz', 'ready']]) {
      const res = await fetch(new URL(route, values.url), { signal: AbortSignal.timeout(5000), redirect: 'error' });
      if (!res.ok || (await res.json()).status !== status) throw Error(route + ' failed');
    }
    console.log('ready');
  } else {
    const dir = path.resolve(values['data-dir']);
    if (command === 'backup:create') await backup(dir, path.resolve(values.out));
    if (command === 'backup:restore') await restore(dir, path.resolve(values.archive));
    if (command === 'storage:verify') console.log(JSON.stringify(verify(dir)));
  }
} catch (error) {
  console.error(error instanceof SyntaxError ? 'Invalid JSON' : error.message);
  process.exitCode = 1;
}
