import http from 'node:http';
import https from 'node:https';
import fs from 'node:fs';
import { canPublishHead } from './auth.js';
import { uploadDefaults } from './config.js';
import { isValidOpaqueId, StorageError } from './storage.js';

class SlidingWindowRateLimiter {
  constructor(limitPerMinute) {
    this.limit = limitPerMinute;
    this.buckets = new Map();
  }

  allow(key, nowMs = Date.now()) {
    const windowStart = nowMs - 60_000;
    let timestamps = this.buckets.get(key) || [];
    timestamps = timestamps.filter((t) => t > windowStart);
    if (timestamps.length >= this.limit) {
      this.buckets.set(key, timestamps);
      return false;
    }
    timestamps.push(nowMs);
    this.buckets.set(key, timestamps);
    if (this.buckets.size > 10_000) {
      for (const [k, list] of this.buckets) {
        if (list.length === 0 || list[list.length - 1] <= windowStart) {
          this.buckets.delete(k);
        }
      }
    }
    return true;
  }
}

// Fixed windows keep one counter per source, even at high request limits.
class SourceRateLimiter {
  constructor(limit = 600, capacity = 10000) {
    this.limit = limit;
    this.capacity = capacity;
    this.buckets = new Map();
  }

  allow(ip, now = Date.now()) {
    let bucket = this.buckets.get(ip);
    if (bucket) this.buckets.delete(ip);
    else if (this.buckets.size >= this.capacity) this.buckets.delete(this.buckets.keys().next().value);
    if (!bucket || now >= bucket.expires) bucket = { expires: now + 60000, count: 0 };
    this.buckets.set(ip, bucket);
    if (bucket.count >= this.limit) return false;
    bucket.count++;
    return true;
  }
}

function uploadAdmission(config) {
  const limits = { ...uploadDefaults, ...config };
  const tenantBytes = new Map();
  let bytes = 0;
  let count = 0;

  return async (req, res, namespace, maxBytes, consume) => {
    const declared = req.headers['content-length'] === undefined ? null : Number(req.headers['content-length']);
    if (declared !== null && declared > maxBytes) throw new StorageError(413, 'payload_too_large');

    // A chunked body can use the entire route limit.
    const reserved = declared ?? maxBytes;
    const tenant = tenantBytes.get(namespace) ?? 0;
    if (reserved > limits.maxConcurrentUploadBytes - bytes || count >= limits.maxInFlightUploads) {
      throw new StorageError(503, 'upload_capacity_exhausted');
    }
    if (reserved > limits.maxTenantUploadBytes - tenant) {
      throw new StorageError(429, 'namespace_upload_capacity_exhausted');
    }
    bytes += reserved;
    count++;
    tenantBytes.set(namespace, tenant + reserved);
    // The request can fail while an async staging file is still opening.
    const stop = () => req.destroy();
    req.on('error', stop);
    const timer = setTimeout(stop, limits.uploadTimeoutMs);
    try {
      if (req.headers.expect?.toLowerCase() === '100-continue') res.writeContinue();
      return await consume(boundedChunks(req, reserved, declared), reserved);
    } finally {
      clearTimeout(timer);
      req.off('error', stop);
      bytes -= reserved;
      count--;
      const remaining = tenantBytes.get(namespace) - reserved;
      if (remaining === 0) tenantBytes.delete(namespace);
      else tenantBytes.set(namespace, remaining);
    }
  };
}

async function* boundedChunks(req, limit, declared) {
  let size = 0;
  for await (const chunk of req.iterator({ destroyOnReturn: false })) {
    size += chunk.length;
    if (size > limit) throw new StorageError(413, 'payload_too_large');
    yield chunk;
  }
  if (!req.complete || (declared !== null && size !== declared)) throw new StorageError(400, 'bad_request');
}

async function readHead(chunks, capacity) {
  const body = Buffer.allocUnsafe(capacity);
  let offset = 0;
  for await (const chunk of chunks) offset += chunk.copy(body, offset);
  return body.subarray(0, offset);
}

export function createSyncServer({ config, authenticator, storage }) {
  const sources = new SourceRateLimiter(config.preAuthRateLimitPerMinute, config.maxSourceIps);
  const rateLimiter = new SlidingWindowRateLimiter(config.rateLimitPerMinute);

  const upload = uploadAdmission(config);

  const handler = async (req, res) => {
    setSecurityHeaders(res);
    try {
      const rawPath = req.url.split('?')[0];
      if (!rawPath.startsWith('/') || rawPath.startsWith('//') || rawPath.includes('\\') ||
          rawPath.split('/').some(part => ['.', '..'].includes(decodePathSegment(part)))) {
        return sendJson(res, 400, { error: 'bad_request' });
      }
      const url = new URL(req.url, 'http://localhost');
      const pathname = url.pathname;
      const method = (req.method || 'GET').toUpperCase();

      if (pathname === '/healthz' && method === 'GET') {
        return sendJson(res, 200, { status: 'ok', service: 'passvault-sync-server', version: '1.0.0' });
      }
      if (pathname === '/readyz' && method === 'GET') {
        storage.checkWritable();
        return sendJson(res, 200, { status: 'ready' });
      }

      const objectMatch = /^\/v1\/n\/([^/]+)\/objects\/([^/]+)$/.exec(pathname);
      const headsListMatch = /^\/v1\/n\/([^/]+)\/heads$/.exec(pathname);
      const headMatch = /^\/v1\/n\/([^/]+)\/heads\/([^/]+)$/.exec(pathname);

      if (!objectMatch && !headsListMatch && !headMatch) {
        return sendJson(res, 404, { error: 'not_found' });
      }

      const namespace = decodePathSegment(
        objectMatch ? objectMatch[1] : headsListMatch ? headsListMatch[1] : headMatch[1],
      );
      if (!isValidOpaqueId(namespace)) throw new StorageError(400, 'invalid_namespace');
      const requiredScope = method === 'GET' || method === 'HEAD' ? 'read' : 'write';
      if (!sources.allow(req.socket.remoteAddress || 'unknown')) {
        res.setHeader('Retry-After', '60');
        return sendJson(res, 429, { error: 'rate_limited' });
      }
      const auth = authenticator.authenticate(req.headers.authorization, namespace, requiredScope);
      if (!auth.ok) {
        return sendJson(res, auth.status, { error: auth.code });
      }

      const clientKey = `${auth.principalId}:${req.socket?.remoteAddress || 'unknown'}`;
      if (!rateLimiter.allow(clientKey)) {
        res.setHeader('Retry-After', '60');
        return sendJson(res, 429, { error: 'rate_limited' });
      }

      function currentWriter() {
        if (req.socket.destroyed) throw new StorageError(400, 'upload_aborted');
        const current = authenticator.authenticate(req.headers.authorization, namespace, 'write');
        if (!current.ok) throw new StorageError(current.status, current.code);
        if (current.principalId !== auth.principalId) throw new StorageError(403, 'principal_changed');
        return current;
      }

      if (objectMatch) {
        const objectId = decodePathSegment(objectMatch[2]);
        if (method === 'PUT') {
          storage.objectPath(namespace, objectId);
          const expectedSha = req.headers['x-content-sha256']
            ? String(req.headers['x-content-sha256']).trim()
            : null;
          const result = await upload(req, res, namespace, config.maxObjectBytes, (chunks) =>
            storage.streamImmutableObject(namespace, objectId, chunks, expectedSha, currentWriter),
          );
          res.setHeader('ETag', result.etag);
          return sendJson(res, result.created ? 201 : 200, {
            id: objectId,
            sha256: result.sha256,
            created: result.created,
          });
        }
        if (method === 'GET') {
          const obj = storage.getObject(namespace, objectId);
          if (!obj) return sendJson(res, 404, { error: 'not_found' });
          res.writeHead(200, {
            'Content-Type': 'application/octet-stream',
            'Content-Length': String(obj.bytes.length),
            ETag: obj.etag,
            'X-Content-SHA256': obj.sha256,
          });
          return res.end(obj.bytes);
        }
        return sendJson(res, 405, { error: 'method_not_allowed' });
      }

      if (headsListMatch) {
        if (method !== 'GET') return sendJson(res, 405, { error: 'method_not_allowed' });
        const limit = Number.parseInt(url.searchParams.get('limit') || '50', 10) || 50;
        const cursor = url.searchParams.get('cursor');
        return sendJson(res, 200, storage.listHeads(namespace, { limit, cursor }));
      }

      if (headMatch) {
        const deviceId = decodePathSegment(headMatch[2]);
        if (method === 'GET') {
          const head = storage.getHead(namespace, deviceId);
          if (!head) return sendJson(res, 404, { error: 'not_found' });
          res.writeHead(200, {
            'Content-Type': 'application/octet-stream',
            'Content-Length': String(head.bytes.length),
            ETag: head.etag,
          });
          return res.end(head.bytes);
        }
        if (method === 'PUT') {
          storage.headPath(namespace, deviceId);
          if (!canPublishHead(auth, deviceId)) throw new StorageError(403, 'head_forbidden');
          const ifMatch = req.headers['if-match'] ? String(req.headers['if-match']) : null;
          const ifNoneMatch = req.headers['if-none-match']
            ? String(req.headers['if-none-match']).trim()
            : null;
          const result = await upload(req, res, namespace, config.maxHeadBytes, async (chunks, reserved) => {
            const body = await readHead(chunks, reserved);
            return storage.compareAndSetHead(namespace, deviceId, body, { ifMatch, ifNoneMatch, writer: currentWriter() });
          });
          res.setHeader('ETag', result.etag);
          return sendJson(res, result.created ? 201 : 200, {
            deviceId,
            etag: result.etag,
          });
        }
        return sendJson(res, 405, { error: 'method_not_allowed' });
      }
    } catch (err) {
      if (err instanceof StorageError) {
        if (err.code.endsWith('upload_capacity_exhausted')) res.setHeader('Retry-After', '1');
        return sendJson(res, err.status, { error: err.code });
      }
      if (err && err.code === 'bad_request') {
        return sendJson(res, 400, { error: 'bad_request' });
      }
      return sendJson(res, 500, { error: 'internal_error' });
    }
  };

  const server = config.tlsCertPath && config.tlsKeyPath
    ? https.createServer({
      cert: fs.readFileSync(config.tlsCertPath),
      key: fs.readFileSync(config.tlsKeyPath),
      minVersion: 'TLSv1.3',
    }, handler)
    : http.createServer(handler);
  // Node's automatic 100 Continue would invite the body before admission.
  server.on('checkContinue', (req, res) => server.emit('request', req, res));
  return server;
}

function setSecurityHeaders(res) {
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
}

function sendJson(res, status, payload) {
  if (res.destroyed || res.socket?.destroyed) return;
  if (!res.req.complete || res.req.readableLength > 0) res.setHeader('Connection', 'close');
  const body = Buffer.from(JSON.stringify(payload), 'utf8');
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': String(body.length),
  });
  res.end(body);
}

function decodePathSegment(raw) {
  try {
    return decodeURIComponent(raw);
  } catch {
    const err = new Error('bad_request');
    err.code = 'bad_request';
    throw err;
  }
}
