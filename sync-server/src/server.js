import http from 'node:http';
import https from 'node:https';
import fs from 'node:fs';
import { StorageError } from './storage.js';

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

export function createSyncServer({ config, authenticator, storage }) {
  const sources = new SourceRateLimiter(config.preAuthRateLimitPerMinute, config.maxSourceIps);
  const rateLimiter = new SlidingWindowRateLimiter(config.rateLimitPerMinute);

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

      if (objectMatch) {
        const objectId = decodePathSegment(objectMatch[2]);
        if (method === 'PUT') {
          const body = await readBodyBounded(req, config.maxObjectBytes);
          const expectedSha = req.headers['x-content-sha256']
            ? String(req.headers['x-content-sha256']).trim()
            : null;
          const result = storage.putImmutableObject(namespace, objectId, body, expectedSha);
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
          const body = await readBodyBounded(req, config.maxHeadBytes);
          const ifMatch = req.headers['if-match'] ? String(req.headers['if-match']) : null;
          const ifNoneMatch = req.headers['if-none-match']
            ? String(req.headers['if-none-match']).trim()
            : null;
          const result = storage.compareAndSetHead(namespace, deviceId, body, {
            ifMatch,
            ifNoneMatch,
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
        return sendJson(res, err.status, { error: err.code });
      }
      if (err && err.code === 'payload_too_large') {
        return sendJson(res, 413, { error: 'payload_too_large' });
      }
      if (err && err.code === 'bad_request') {
        return sendJson(res, 400, { error: 'bad_request' });
      }
      return sendJson(res, 500, { error: 'internal_error' });
    }
  };

  if (config.tlsCertPath && config.tlsKeyPath) {
    return https.createServer(
      {
        cert: fs.readFileSync(config.tlsCertPath),
        key: fs.readFileSync(config.tlsKeyPath),
        minVersion: 'TLSv1.3',
      },
      handler,
    );
  }
  return http.createServer(handler);
}

function setSecurityHeaders(res) {
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
}

function sendJson(res, status, payload) {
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

function readBodyBounded(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const declaredLength = req.headers['content-length']
      ? Number.parseInt(String(req.headers['content-length']), 10)
      : null;
    if (declaredLength !== null && Number.isFinite(declaredLength) && declaredLength > maxBytes) {
      req.resume();
      const err = new Error('payload_too_large');
      err.code = 'payload_too_large';
      reject(err);
      return;
    }
    const chunks = [];
    let total = 0;
    let overflowed = false;
    req.on('data', (chunk) => {
      if (overflowed) return;
      total += chunk.length;
      if (total > maxBytes) {
        overflowed = true;
        chunks.length = 0;
        req.resume();
        const err = new Error('payload_too_large');
        err.code = 'payload_too_large';
        reject(err);
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (!overflowed) resolve(Buffer.concat(chunks));
    });
    req.on('error', (err) => {
      if (!overflowed) reject(err);
    });
  });
}
