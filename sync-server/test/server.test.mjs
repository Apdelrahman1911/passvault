import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { TokenAuthenticator } from '../src/auth.js';
import { loadConfig } from '../src/config.js';
import { SyncStorage } from '../src/storage.js';
import { createSyncServer } from '../src/server.js';

describe('PassVault Self-Hosted Zero-Knowledge Sync Server', () => {
  let tmpDir;
  let server;
  let baseUrl;
  const ns = 'ns_0123456789abcdef0123456789ab';
  const otherNs = 'ns_fedcba9876543210fedcba98765432';
  const rwToken = 'pv_rw_' + crypto.randomBytes(24).toString('hex');
  const roToken = 'pv_ro_' + crypto.randomBytes(24).toString('hex');
  const revokedToken = 'pv_rev_' + crypto.randomBytes(24).toString('hex');

  it('rejects malformed token restrictions and enforces the exact expiry', () => {
    const record = { id: 'device', namespaces: [ns], tokenSha256: TokenAuthenticator.hashToken(roToken) };
    assert.throws(() => new TokenAuthenticator([{ ...record, scopes: 'read' }]), /scopes/);
    for (const expiresAt of ['', 'invalid', false]) {
      assert.throws(() => new TokenAuthenticator([{ ...record, expiresAt }]), /expiry/);
    }
    const auth = new TokenAuthenticator([{ ...record, expiresAt: new Date(1000).toISOString() }]);
    assert.equal(auth.authenticate('Bearer ' + roToken, ns, 'read', 999).ok, true);
    assert.equal(auth.authenticate('Bearer ' + roToken, ns, 'read', 1000).code, 'token_expired');
  });

  it('rejects incomplete TLS configuration even when proxy mode is allowed', () => {
    for (const name of ['PASSVAULT_SYNC_TLS_CERT_PATH', 'PASSVAULT_SYNC_TLS_KEY_PATH']) {
      assert.throws(() => loadConfig({ PASSVAULT_SYNC_ALLOW_INSECURE_HTTP: 'true', [name]: 'configured' }),
        /both a certificate and a private key/);
    }
  });

  before(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pv-sync-test-'));
    const authenticator = new TokenAuthenticator([
      {
        id: 'dev_11223344556677889900aabbcc',
        tokenSha256: TokenAuthenticator.hashToken(rwToken),
        namespaces: [ns],
        scopes: ['read', 'write'],
      },
      {
        id: 'device-ro',
        tokenSha256: TokenAuthenticator.hashToken(roToken),
        namespaces: [ns],
        scopes: ['read'],
      },
      {
        id: 'device-revoked',
        tokenSha256: TokenAuthenticator.hashToken(revokedToken),
        namespaces: [ns],
        scopes: ['read', 'write'],
        revoked: true,
      },
    ]);
    const storage = new SyncStorage(tmpDir, { maxNamespaceBytes: 1024 * 1024 });
    server = createSyncServer({
      config: {
        host: '127.0.0.1',
        port: 0,
        maxObjectBytes: 64 * 1024,
        maxHeadBytes: 16 * 1024,
        maxNamespaceBytes: 1024 * 1024,
        rateLimitPerMinute: 200,
        allowInsecureHttp: true,
        tlsCertPath: null,
        tlsKeyPath: null,
      },
      authenticator,
      storage,
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    const addr = server.address();
    baseUrl = `http://127.0.0.1:${addr.port}`;
  });

  after(async () => {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('exposes /healthz and /readyz without authentication', async () => {
    const h = await fetch(`${baseUrl}/healthz`);
    assert.equal(h.status, 200);
    assert.equal((await h.json()).status, 'ok');

    const r = await fetch(`${baseUrl}/readyz`);
    assert.equal(r.status, 200);
    assert.equal((await r.json()).status, 'ready');
  });

  it('enforces bearer auth, revoked tokens, namespace ACLs, and read-only scopes', async () => {
    const objId = 'obj_0123456789abcdef0123456789';
    const noAuth = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`);
    assert.equal(noAuth.status, 401);

    const revoked = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      headers: { Authorization: `Bearer ${revokedToken}` },
    });
    assert.equal(revoked.status, 401);

    const wrongNs = await fetch(`${baseUrl}/v1/n/${otherNs}/objects/${objId}`, {
      headers: { Authorization: `Bearer ${rwToken}` },
    });
    assert.equal(wrongNs.status, 403);

    const roWrite = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${roToken}` },
      body: Buffer.from('opaque-ciphertext'),
    });
    assert.equal(roWrite.status, 403);
  });

  it('stores immutable objects with SHA-256 verification and rejects conflicting overwrites', async () => {
    const objId = 'obj_abcdef0123456789abcdef0123';
    const payload = crypto.randomBytes(256);
    const digest = crypto.createHash('sha256').update(payload).digest('hex');

    const badHash = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}`, 'X-Content-SHA256': '0'.repeat(64) },
      body: payload,
    });
    assert.equal(badHash.status, 400);

    const created = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}`, 'X-Content-SHA256': digest },
      body: payload,
    });
    assert.equal(created.status, 201);

    // Idempotent retry with identical bytes succeeds with 200
    const retry = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}`, 'X-Content-SHA256': digest },
      body: payload,
    });
    assert.equal(retry.status, 200);

    // Different content under same immutable ID is rejected with 409
    const conflict = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}` },
      body: crypto.randomBytes(256),
    });
    assert.equal(conflict.status, 409);

    const fetched = await fetch(`${baseUrl}/v1/n/${ns}/objects/${objId}`, {
      headers: { Authorization: `Bearer ${roToken}` },
    });
    assert.equal(fetched.status, 200);
    assert.deepEqual(Buffer.from(await fetched.arrayBuffer()), payload);
  });

  it('enforces strong ETag compare-and-swap on device heads and lists heads with pagination', async () => {
    const deviceId = 'dev_11223344556677889900aabbcc';
    const head1 = Buffer.from('encrypted-manifest-v1');
    const head2 = Buffer.from('encrypted-manifest-v2');

    // Missing precondition -> 428
    const noCond = await fetch(`${baseUrl}/v1/n/${ns}/heads/${deviceId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}` },
      body: head1,
    });
    assert.equal(noCond.status, 428);

    // Create-only -> 201
    const createRes = await fetch(`${baseUrl}/v1/n/${ns}/heads/${deviceId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}`, 'If-None-Match': '*' },
      body: head1,
    });
    assert.equal(createRes.status, 201);
    const etag1 = createRes.headers.get('etag');
    assert.ok(etag1);

    // Stale ETag -> 412 Precondition Failed
    const stale = await fetch(`${baseUrl}/v1/n/${ns}/heads/${deviceId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}`, 'If-Match': '"deadbeef"' },
      body: head2,
    });
    assert.equal(stale.status, 412);

    // Matching ETag -> 200
    const updated = await fetch(`${baseUrl}/v1/n/${ns}/heads/${deviceId}`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}`, 'If-Match': etag1 },
      body: head2,
    });
    assert.equal(updated.status, 200);

    const listRes = await fetch(`${baseUrl}/v1/n/${ns}/heads?limit=10`, {
      headers: { Authorization: `Bearer ${roToken}` },
    });
    assert.equal(listRes.status, 200);
    const listing = await listRes.json();
    assert.equal(listing.heads.length, 1);
    assert.equal(listing.heads[0].deviceId, deviceId);
  });

  it('rejects path traversal and non-opaque identifiers', async () => {
    const bad = await fetch(`${baseUrl}/v1/n/${ns}/objects/..%2F..%2Fetc%2Fpasswd`, {
      headers: { Authorization: `Bearer ${rwToken}` },
    });
    assert.equal(bad.status, 400);
  });

  it('rejects oversized object payloads with 413 and enforces namespace byte quotas with 507', async () => {
    const oversized = await fetch(`${baseUrl}/v1/n/${ns}/objects/obj_oversized0000000000000000`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${rwToken}` },
      body: Buffer.alloc(65 * 1024, 0xab),
    });
    assert.equal(oversized.status, 413);

    const tinyDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pv-sync-quota-'));
    try {
      const tinyStorage = new SyncStorage(tinyDir, { maxNamespaceBytes: 8192 });
      tinyStorage.putImmutableObject(ns, 'obj_quota_item_000000000001', Buffer.alloc(100, 1));
      const restarted = new SyncStorage(tinyDir, { maxNamespaceBytes: 8192 });
      assert.equal(restarted.namespaceUsageBytes(ns), 8192);
      assert.throws(
        () => restarted.putImmutableObject(ns, 'obj_quota_item_000000000002', Buffer.alloc(100, 2)),
        (err) => err && err.status === 507 && err.code === 'namespace_quota_exceeded',
      );
    } finally {
      fs.rmSync(tinyDir, { recursive: true, force: true });
    }
  });

  it('limits unauthenticated requests before invoking token verification', async t => {
    let verified = 0;
    const limited = createSyncServer({
      config: { preAuthRateLimitPerMinute: 2 },
      authenticator: { authenticate() { verified++; return { ok: false, status: 401, code: 'unauthorized' }; } },
    });
    await new Promise(resolve => limited.listen(0, '127.0.0.1', resolve));
    t.after(() => new Promise(resolve => limited.close(resolve)));
    const url = `http://127.0.0.1:${limited.address().port}/v1/n/${ns}/heads`;
    assert.equal((await fetch(url)).status, 401);
    assert.equal((await fetch(url, { headers: { Authorization: 'Bearer invalid' } })).status, 401);
    assert.equal((await fetch(url, { headers: { 'X-Forwarded-For': '192.0.2.1' } })).status, 429);
    assert.equal(verified, 2);
  });

  it('enforces per-client rate limiting with 429 and preserves durable state across restart', async () => {
    const rlDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pv-sync-rl-'));
    const auth = new TokenAuthenticator([
      {
        id: 'rl-device',
        tokenSha256: TokenAuthenticator.hashToken(rwToken),
        namespaces: [ns],
        scopes: ['read', 'write'],
      },
    ]);
    const rlStorage = new SyncStorage(rlDir, { maxNamespaceBytes: 1024 * 1024 });
    const rlServer = createSyncServer({
      config: {
        host: '127.0.0.1',
        port: 0,
        maxObjectBytes: 64 * 1024,
        maxHeadBytes: 16 * 1024,
        maxNamespaceBytes: 1024 * 1024,
        rateLimitPerMinute: 2,
        allowInsecureHttp: true,
        tlsCertPath: null,
        tlsKeyPath: null,
      },
      authenticator: auth,
      storage: rlStorage,
    });
    await new Promise((resolve) => rlServer.listen(0, '127.0.0.1', resolve));
    const rlUrl = `http://127.0.0.1:${rlServer.address().port}`;
    try {
      const r1 = await fetch(`${rlUrl}/v1/n/${ns}/heads`, { headers: { Authorization: `Bearer ${rwToken}` } });
      const r2 = await fetch(`${rlUrl}/v1/n/${ns}/heads`, { headers: { Authorization: `Bearer ${rwToken}` } });
      const r3 = await fetch(`${rlUrl}/v1/n/${ns}/heads`, { headers: { Authorization: `Bearer ${rwToken}` } });
      assert.equal(r1.status, 200);
      assert.equal(r2.status, 200);
      assert.equal(r3.status, 429);

      // Durable persistence across fresh storage instantiation
      rlStorage.putImmutableObject(ns, 'obj_durable_restart_000001', Buffer.from('cipher-bytes'));
      const reopened = new SyncStorage(rlDir, { maxNamespaceBytes: 1024 * 1024 });
      const loaded = reopened.getObject(ns, 'obj_durable_restart_000001');
      assert.ok(loaded);
      assert.deepEqual(loaded.bytes, Buffer.from('cipher-bytes'));
    } finally {
      await new Promise((resolve) => rlServer.close(resolve));
      fs.rmSync(rlDir, { recursive: true, force: true });
    }
  });
});
