import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { pipeline } from 'node:stream/promises';
import { createGzip, createGunzip } from 'node:zlib';
import { DEVICE_ID_PATTERN, isValidOpaqueId } from './storage.js';

const id = '[A-Za-z0-9_-]{16,128}';
const allowed = new RegExp('^namespaces/' + id + '/(?:heads/' + DEVICE_ID_PATTERN + '\\.head|objects/' + id + '\\.bin(?:\\.sha256)?)$');
const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const entries = dir => fs.readdirSync(dir, { withFileTypes: true });

function list(dir, live, issues = []) {
  if (!fs.statSync(dir).isDirectory()) throw Error('Invalid data directory');
  if (!live) {
    for (const entry of entries(dir)) {
      if (entry.name.endsWith('.tmp')) issues.push('Orphan temp file: ' + entry.name);
    }
  }
  const root = path.join(dir, 'namespaces');
  if (!fs.existsSync(root)) return [];
  if (!fs.lstatSync(root).isDirectory()) throw Error('Invalid namespaces directory');
  const files = [];
  for (const ns of entries(root)) {
    if (!ns.isDirectory() || !isValidOpaqueId(ns.name)) throw Error('Unexpected namespace entry');
    for (const sub of entries(path.join(root, ns.name))) {
      if (!sub.isDirectory() || !['heads', 'objects'].includes(sub.name)) throw Error('Unexpected namespace directory');
      const prefix = path.join('namespaces', ns.name, sub.name);
      for (const f of entries(path.join(dir, prefix))) {
        const name = path.join(prefix, f.name);
        if (f.isFile() && f.name.endsWith('.tmp')) {
          if (!live) issues.push('Orphan temp file: ' + name);
          continue;
        }
        if (!f.isFile() || !allowed.test(name)) throw Error('Unexpected storage entry: ' + name);
        files.push(name);
      }
    }
  }
  return files;
}

function checkObject(dir, name, digest) {
  const objectId = path.basename(name, '.bin');
  const expected = /^[a-f0-9]{64}$/.test(objectId) ? objectId : fs.readFileSync(path.join(dir, name + '.sha256'), 'utf8');
  if (expected !== digest) throw Error('Object digest mismatch: ' + name);
}

export function verify(dir) {
  const issues = [];
  const files = list(dir, false, issues);
  for (const name of files) {
    try {
      if (name.endsWith('.bin')) checkObject(dir, name, hash(fs.readFileSync(path.join(dir, name))));
      if (name.endsWith('.sha256') && !fs.existsSync(path.join(dir, name.slice(0, -7)))) issues.push('Orphan digest: ' + name);
    } catch (error) {
      issues.push(error.message);
    }
  }
  if (issues.length) throw Error(issues.join('\n'));
  return { verifiedObjects: files.filter(n => n.endsWith('.bin')).length };
}

// A restricted ustar profile: regular files named by ordinal, then an index
// binding each ordinal to its storage path and digest. No filesystem extraction
// of archive-supplied tar names, links, extensions or directory entries.
function* member(name, bytes) {
  const h = Buffer.alloc(512);
  h.write(name);
  h.write('0000600\0', 100);
  h.write('0000000\0', 108);
  h.write('0000000\0', 116);
  h.write(bytes.length.toString(8).padStart(11, '0'), 124);
  h.write('00000000000', 136);
  h.fill(32, 148, 156);
  h.write('0', 156);
  h.write('ustar\0', 257);
  h.write('00', 263);
  h.write(h.reduce((a,b) => a+b, 0).toString(8).padStart(6,'0') + '\0 ', 148);
  yield h;
  yield bytes;
  yield Buffer.alloc((512 - bytes.length % 512) % 512);
}

function* snapshot(dir) {
  const index = [];
  function* add(name) {
    const bytes = fs.readFileSync(path.join(dir, name));
    const digest = hash(bytes);
    if (name.endsWith('.bin')) checkObject(dir, name, digest);
    yield* member(String(index.length), bytes);
    index.push([name, digest]);
  }
  for (const name of list(dir, true)) if (name.endsWith('.head')) yield* add(name);
  for (const name of list(dir, true)) {
    if (!name.endsWith('.bin')) continue;
    if (!/^[a-f0-9]{64}$/.test(path.basename(name, '.bin'))) yield* add(name + '.sha256');
    yield* add(name);
  }
  const manifest = Buffer.from(JSON.stringify(index));
  if (manifest.length > 64 * 1024 ** 2) throw Error('Archive index too large');
  yield* member('index.json', manifest);
  yield Buffer.alloc(1024);
}

export async function backup(dir, out) {
  const stage = fs.mkdtempSync(path.join(path.dirname(out), '.pv-backup-'));
  const archive = path.join(stage, 'archive');
  try {
    await pipeline(snapshot(dir), createGzip(), fs.createWriteStream(archive, { flags: 'wx', mode: 0o600 }));
    fs.linkSync(archive, out);
  } finally { fs.rmSync(stage, { recursive: true, force: true }); }
}

async function unpack(archive, stage) {
  const MAX_UNPACKED_FILES = 100_000;
  const MAX_UNPACKED_BYTES = 1024 * 1024 * 1024;
  const files = [];
  let totalBytes = 0;
  let pending = Buffer.alloc(0);
  let size = null;
  let indexed = false;
  let ended = 0;
  const input = fs.createReadStream(archive);
  const gz = createGunzip();
  const feed = pipeline(input, gz);
  feed.catch(() => {});
  try {
    let parts = [], remaining = 0;
    for await (const chunk of gz) {
      pending = Buffer.concat([pending, chunk]);
      while (true) {
        if (size === null) {
          if (pending.length < 512) break;
          const h = pending.subarray(0,512);
          pending = pending.subarray(512);
          if (h.every(b => b === 0)) { ended++; continue; }
          if (ended || indexed) throw Error('Unexpected archive member');
          const name = h.toString('ascii',0,100).replace(/\0+$/, '');
          const octal = h.toString('ascii',124,135);
          const checksum = Number.parseInt(h.toString('ascii',148,154),8);
          if (!/^[0-7]{11}$/.test(octal) || h[156] !== 48 || h.readUInt8(345) !== 0 ||
              checksum !== h.reduce((a,b,i) => a + (i >= 148 && i < 156 ? 32 : b),0)) throw Error('Invalid tar header');
          indexed = name === 'index.json';
          if (!indexed && name !== String(files.length)) throw Error('Unexpected tar name');
          if (!indexed && files.length >= MAX_UNPACKED_FILES) throw Error('Archive file limit exceeded');
          size = Number.parseInt(octal,8);
          if (size > 64 * 1024 ** 2) throw Error('Archive member too large');
          totalBytes += size;
          if (totalBytes > MAX_UNPACKED_BYTES) throw Error('Archive total size limit exceeded');
          remaining = Math.ceil(size/512)*512;
          parts = [];
        }
        const n = Math.min(remaining, pending.length);
        if (n) parts.push(pending.subarray(0,n));
        pending = pending.subarray(n);
        remaining -= n;
        if (remaining) break;
        const bytes = Buffer.concat(parts).subarray(0,size);
        if (!indexed) {
          fs.writeFileSync(path.join(stage,String(files.length)),bytes,{ mode: 0o600, flag: 'wx' });
          files.push(hash(bytes));
        } else {
          const index = JSON.parse(bytes);
          if (!Array.isArray(index) || index.length !== files.length) throw Error('Incomplete archive index');
          const seen = new Set();
          index.forEach(([name,digest], i) => {
            if (typeof name !== 'string' || !allowed.test(name) || seen.has(name) || digest !== files[i]) throw Error('Invalid archive index or digest');
            seen.add(name);
            const dest = path.join(stage,name);
            fs.mkdirSync(path.dirname(dest),{recursive:true,mode:0o700});
            fs.renameSync(path.join(stage,String(i)),dest);
            if (hash(fs.readFileSync(dest)) !== digest) throw Error('Restored digest mismatch: ' + name);
          });
        }
        size = null;
      }
    }
    await feed;
    if (!indexed || ended < 2 || size !== null || pending.length) throw Error('Truncated archive');
  } finally { gz.destroy(); input.destroy(); }
}

export async function restore(dir, archive) {
  if (fs.existsSync(dir) && (!fs.lstatSync(dir).isDirectory() || entries(dir).length)) throw Error('Restore requires a fresh directory');
  const stage = fs.mkdtempSync(path.join(path.dirname(dir), '.pv-restore-'));
  try {
    await unpack(archive, stage);
    verify(stage);
    fs.renameSync(stage, dir);
  } finally { fs.rmSync(stage, { recursive: true, force: true }); }
}
