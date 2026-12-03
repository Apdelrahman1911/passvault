import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

// Strict opaque identifiers only (16–128 chars of URL-safe base64/hex/hyphen/underscore).
// Prevents path traversal, dot segments, slashes, and control characters.
const OPAQUE_ID_REGEX = /^[A-Za-z0-9_-]{16,128}$/;

export function isValidOpaqueId(value) {
  return typeof value === 'string' && OPAQUE_ID_REGEX.test(value);
}

/**
 * Durable filesystem store for immutable encrypted sync objects and
 * strong-ETag compare-and-swap device heads.
 */
export class SyncStorage {
  constructor(dataDir, { maxNamespaceBytes, maxObjectsPerNamespace = 10000, minObjectChargeBytes = 4096 }) {
    this.usageCache = new Map();
    this.minObjectChargeBytes = minObjectChargeBytes;
    this.maxObjectsPerNamespace = maxObjectsPerNamespace;
    this.dataDir = path.resolve(dataDir);
    this.maxNamespaceBytes = maxNamespaceBytes;
    fs.mkdirSync(this.dataDir, { recursive: true, mode: 0o700 });
  }

  checkWritable() {
    fs.accessSync(this.dataDir, fs.constants.R_OK | fs.constants.W_OK);
  }

  namespaceRoot(namespace) {
    if (!isValidOpaqueId(namespace)) {
      throw new StorageError(400, 'invalid_namespace');
    }
    const root = path.resolve(this.dataDir, 'namespaces', namespace);
    if (!root.startsWith(path.resolve(this.dataDir, 'namespaces') + path.sep)) {
      throw new StorageError(400, 'invalid_namespace');
    }
    return root;
  }

  objectPath(namespace, objectId) {
    if (!isValidOpaqueId(objectId)) {
      throw new StorageError(400, 'invalid_object_id');
    }
    const dir = path.join(this.namespaceRoot(namespace), 'objects');
    const file = path.resolve(dir, `${objectId}.bin`);
    if (!file.startsWith(dir + path.sep)) {
      throw new StorageError(400, 'invalid_object_id');
    }
    return { dir, file };
  }

  headPath(namespace, deviceId) {
    if (!isValidOpaqueId(deviceId)) {
      throw new StorageError(400, 'invalid_device_id');
    }
    const dir = path.join(this.namespaceRoot(namespace), 'heads');
    const file = path.resolve(dir, `${deviceId}.head`);
    if (!file.startsWith(dir + path.sep)) {
      throw new StorageError(400, 'invalid_device_id');
    }
    return { dir, file };
  }

  namespaceUsage(namespace) {
    const root = this.namespaceRoot(namespace);
    let count = 0;
    let total = 0;
    for (const sub of ['objects', 'heads']) {
      const dir = path.join(root, sub);
      if (!fs.existsSync(dir)) continue;
      for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        if (!entry.isFile()) continue;
        if (entry.name.endsWith('.bin') || entry.name.endsWith('.head')) count++;
        total += Math.max(this.minObjectChargeBytes, fs.statSync(path.join(dir, entry.name)).size);
      }
    }
    return { total, count };
  }

  namespaceUsageBytes(namespace) {
    return this.namespaceUsage(namespace).total;
  }

  // This store serializes writes synchronously. Publish the new counters only
  // after the durable write completes. A partial write or restart forces a rescan.
  writeWithinQuota(namespace, addedEntries, additionalBytes, write) {
    let usage = this.usageCache.get(namespace);
    if (!usage) {
      usage = this.namespaceUsage(namespace);
      if (this.usageCache.size >= 1024) this.usageCache.delete(this.usageCache.keys().next().value);
      this.usageCache.set(namespace, usage);
    }
    if (usage.count + addedEntries > this.maxObjectsPerNamespace ||
        usage.total + additionalBytes > this.maxNamespaceBytes) {
      throw new StorageError(507, 'namespace_quota_exceeded');
    }
    try {
      write();
    } catch (err) {
      this.usageCache.delete(namespace);
      throw err;
    }
    usage.count += addedEntries;
    usage.total += additionalBytes;
  }

  /**
   * Create-only immutable object storage. Verifies optional X-Content-SHA256
   * header before durable fsync and atomic rename.
   */
  putImmutableObject(namespace, objectId, bytes, expectedSha256Hex = null) {
    const actualSha256 = sha256Hex(bytes);
    if (expectedSha256Hex !== null && expectedSha256Hex.toLowerCase() !== actualSha256) {
      throw new StorageError(400, 'sha256_mismatch');
    }
    const { dir, file } = this.objectPath(namespace, objectId);
    const addressed = /^[a-f0-9]{64}$/.test(objectId);
    if (addressed && objectId !== actualSha256) throw new StorageError(400, 'sha256_mismatch');
    if (fs.existsSync(file)) {
      const existingSha256 = sha256Hex(fs.readFileSync(file));
      if (existingSha256 === actualSha256) {
        return { created: false, sha256: actualSha256, etag: `"${actualSha256}"` };
      }
      throw new StorageError(409, 'object_already_exists_with_different_content');
    }
    const sidecar = file + '.sha256';
    const charge = size => Math.max(size, this.minObjectChargeBytes);
    const previousSidecar = !addressed && fs.existsSync(sidecar) ? charge(fs.statSync(sidecar).size) : 0;
    const additionalBytes = charge(bytes.length) + (addressed ? 0 : charge(64) - previousSidecar);
    this.writeWithinQuota(namespace, 1, additionalBytes, () => {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
      if (!addressed) writeAtomicDurable(sidecar, actualSha256);
      writeAtomicDurable(file, bytes);
    });
    return { created: true, sha256: actualSha256, etag: `"${actualSha256}"` };
  }

  getObject(namespace, objectId) {
    const { file } = this.objectPath(namespace, objectId);
    if (!fs.existsSync(file)) {
      return null;
    }
    const bytes = fs.readFileSync(file);
    const digest = sha256Hex(bytes);
    return { bytes, sha256: digest, etag: `"${digest}"` };
  }

  listHeads(namespace, { limit = 50, cursor = null } = {}) {
    const dir = path.join(this.namespaceRoot(namespace), 'heads');
    if (!fs.existsSync(dir)) {
      return { heads: [], nextCursor: null };
    }
    const boundedLimit = Math.max(1, Math.min(200, limit));
    const names = fs
      .readdirSync(dir)
      .filter((name) => name.endsWith('.head'))
      .map((name) => name.slice(0, -'.head'.length))
      .sort();

    const startIndex = cursor ? names.findIndex((id) => id > cursor) : 0;
    if (startIndex < 0) {
      return { heads: [], nextCursor: null };
    }
    const page = names.slice(startIndex, startIndex + boundedLimit);
    const heads = page.map((deviceId) => {
      const bytes = fs.readFileSync(path.join(dir, `${deviceId}.head`));
      return {
        deviceId,
        etag: `"${sha256Hex(bytes)}"`,
        sizeBytes: bytes.length,
      };
    });
    const nextCursor =
      startIndex + boundedLimit < names.length ? page[page.length - 1] : null;
    return { heads, nextCursor };
  }

  getHead(namespace, deviceId) {
    const { file } = this.headPath(namespace, deviceId);
    if (!fs.existsSync(file)) {
      return null;
    }
    const bytes = fs.readFileSync(file);
    const digest = sha256Hex(bytes);
    return { bytes, etag: `"${digest}"` };
  }

  /**
   * Compare-and-swap device head update.
   * Requires either If-None-Match: * (create-only) or If-Match: "<sha256>".
   */
  compareAndSetHead(namespace, deviceId, bytes, { ifMatch = null, ifNoneMatch = null }) {
    if (!ifMatch && ifNoneMatch !== '*') {
      throw new StorageError(428, 'precondition_required');
    }
    const { dir, file } = this.headPath(namespace, deviceId);
    const exists = fs.existsSync(file);
    let existingSize = 0;

    if (ifNoneMatch === '*') {
      if (exists) {
        throw new StorageError(412, 'head_already_exists');
      }
    } else {
      if (!exists) {
        throw new StorageError(412, 'head_missing');
      }
      const existingBytes = fs.readFileSync(file);
      existingSize = existingBytes.length;
      const currentEtag = `"${sha256Hex(existingBytes)}"`;
      if (ifMatch.trim() !== currentEtag) {
        throw new StorageError(412, 'etag_mismatch');
      }
    }

    const previousCharge = exists ? Math.max(this.minObjectChargeBytes, existingSize) : 0;
    const additionalBytes = Math.max(this.minObjectChargeBytes, bytes.length) - previousCharge;
    this.writeWithinQuota(namespace, exists ? 0 : 1, additionalBytes, () => {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
      writeAtomicDurable(file, bytes);
    });
    const nextEtag = `"${sha256Hex(bytes)}"`;
    return { etag: nextEtag, created: !exists };
  }
}

export class StorageError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

function sha256Hex(buffer) {
  return crypto.createHash('sha256').update(buffer).digest('hex');
}

export function writeAtomicDurable(targetPath, bytes) {
  const tmpPath = `${targetPath}.${crypto.randomBytes(8).toString('hex')}.tmp`;
  const fd = fs.openSync(tmpPath, 'wx', 0o600);
  try {
    fs.writeFileSync(fd, bytes);
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  fs.renameSync(tmpPath, targetPath);
  const parent = fs.openSync(path.dirname(targetPath), 'r');
  try { fs.fsyncSync(parent); } finally { fs.closeSync(parent); }
}
