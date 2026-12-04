import crypto from 'node:crypto';
import fs from 'node:fs';

export const SHARED_HEAD_ID = 'passvault_shared_head_v1';
export const VALID_SCOPES = Object.freeze(['read', 'write', 'write:shared-head']);

export function canPublishHead(auth, deviceId) {
  return !!auth && (deviceId === SHARED_HEAD_ID ? auth.canPublishSharedHead === true : auth.principalId === deviceId);
}
const SHA256_HEX = /^[0-9a-f]{64}$/;

/**
 * Constant-time SHA-256 bearer token verifier with per-namespace ACLs.
 * Tokens are stored exclusively as lowercase SHA-256 hex digests in config.
 */
export class TokenAuthenticator {
  constructor(records) {
    this.records = records.map((record) => {
      if (!record || typeof record.id !== 'string' || !record.id.trim()) {
        throw new Error('Token record must have a non-empty id');
      }
      if (typeof record.tokenSha256 !== 'string' || !SHA256_HEX.test(record.tokenSha256.toLowerCase())) {
        throw new Error(`Token record ${record.id} must have a 64-char hex tokenSha256`);
      }
      if (!Array.isArray(record.namespaces) || record.namespaces.length === 0) {
        throw new Error(`Token record ${record.id} must grant at least one namespace`);
      }
      if (record.scopes !== undefined && !Array.isArray(record.scopes)) {
        throw new Error('Token scopes must be an array');
      }
      const expiresAtMs = record.expiresAt == null ? null : Date.parse(record.expiresAt);
      if (expiresAtMs !== null && (typeof record.expiresAt !== 'string' || !Number.isFinite(expiresAtMs))) {
        throw new Error('Invalid token expiry');
      }
      const scopes = new Set(
        Array.isArray(record.scopes) ? record.scopes.filter((s) => VALID_SCOPES.includes(s)) : ['read', 'write'],
      );
      if (scopes.size === 0) {
        throw new Error(`Token record ${record.id} must have at least one valid scope`);
      }
      return {
        id: record.id.trim(),
        digest: Buffer.from(record.tokenSha256.toLowerCase(), 'hex'),
        namespaces: new Set(record.namespaces),
        scopes,
        revoked: Boolean(record.revoked),
        expiresAtMs,
      };
    });
  }

  static fromConfig(config) {
    let rawJson = config.tokensJson;
    if (!rawJson && config.tokensFile) {
      const file = config.tokensFile;
      let key;
      let current;
      const refresh = () => {
        const stat = fs.statSync(file, { bigint: true });
        const version = [stat.ino, stat.ctimeNs, stat.size].join('/');
        if (key !== version) {
          current = new TokenAuthenticator(JSON.parse(fs.readFileSync(file, 'utf8')));
          key = version;
        }
        return current;
      };
      refresh();
      return { authenticate: (...args) => refresh().authenticate(...args) };
    }
    if (!rawJson) {
      return new TokenAuthenticator([]);
    }
    const parsed = JSON.parse(rawJson);
    if (!Array.isArray(parsed)) {
      throw new Error('Token configuration must be a JSON array');
    }
    return new TokenAuthenticator(parsed);
  }

  static hashToken(plaintextToken) {
    return crypto.createHash('sha256').update(plaintextToken, 'utf8').digest('hex');
  }

  authenticate(authorizationHeader, namespace, requiredScope, nowMs = Date.now()) {
    if (typeof authorizationHeader !== 'string' || !authorizationHeader.startsWith('Bearer ')) {
      return { ok: false, status: 401, code: 'missing_bearer' };
    }
    const presented = authorizationHeader.slice('Bearer '.length).trim();
    if (presented.length < 24 || presented.length > 512) {
      return { ok: false, status: 401, code: 'invalid_token' };
    }
    const presentedDigest = crypto.createHash('sha256').update(presented, 'utf8').digest();

    let matched = null;
    for (const record of this.records) {
      if (crypto.timingSafeEqual(record.digest, presentedDigest)) {
        matched = record;
      }
    }
    if (!matched || matched.revoked) {
      return { ok: false, status: 401, code: 'unauthorized' };
    }
    if (matched.expiresAtMs !== null && nowMs >= matched.expiresAtMs) {
      return { ok: false, status: 401, code: 'token_expired' };
    }
    if (!matched.namespaces.has(namespace)) {
      return { ok: false, status: 403, code: 'namespace_forbidden' };
    }
    if (!matched.scopes.has(requiredScope)) {
      return { ok: false, status: 403, code: 'scope_forbidden' };
    }
    return { ok: true, principalId: matched.id, canPublishSharedHead: matched.scopes.has('write:shared-head') };
  }
}
