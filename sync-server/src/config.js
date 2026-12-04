import fs from 'node:fs';
import path from 'node:path';

/**
 * Validated configuration for the PassVault self-hosted zero-knowledge sync server.
 * All secrets are stored only as opaque client-encrypted ciphertexts; the server
 * never receives master passwords, VEKs, or plaintext credentials.
 */
export const uploadDefaults = {
  maxConcurrentUploadBytes: 256 * 1024 * 1024,
  maxTenantUploadBytes: 128 * 1024 * 1024,
  maxInFlightUploads: 32,
  uploadTimeoutMs: 120_000,
};

export function loadConfig(env = process.env) {
  const host = (env.PASSVAULT_SYNC_HOST || '127.0.0.1').trim();
  const port = parsePositiveInt(env.PASSVAULT_SYNC_PORT, 8443, 1, 65535, 'PASSVAULT_SYNC_PORT');
  const dataDir = path.resolve((env.PASSVAULT_SYNC_DATA_DIR || './data').trim());
  const maxObjectBytes = parsePositiveInt(
    env.PASSVAULT_SYNC_MAX_OBJECT_BYTES,
    4 * 1024 * 1024,
    1024,
    64 * 1024 * 1024,
    'PASSVAULT_SYNC_MAX_OBJECT_BYTES',
  );
  const maxHeadBytes = parsePositiveInt(
    env.PASSVAULT_SYNC_MAX_HEAD_BYTES,
    256 * 1024,
    1024,
    4 * 1024 * 1024,
    'PASSVAULT_SYNC_MAX_HEAD_BYTES',
  );
  const maxNamespaceBytes = parsePositiveInt(
    env.PASSVAULT_SYNC_MAX_NAMESPACE_BYTES,
    1024 * 1024 * 1024,
    1024 * 1024,
    100 * 1024 * 1024 * 1024,
    'PASSVAULT_SYNC_MAX_NAMESPACE_BYTES',
  );
  const rateLimitPerMinute = parsePositiveInt(
    env.PASSVAULT_SYNC_RATE_LIMIT_PER_MIN,
    120,
    1,
    10000,
    'PASSVAULT_SYNC_RATE_LIMIT_PER_MIN',
  );
  const allowInsecureHttp = env.PASSVAULT_SYNC_ALLOW_INSECURE_HTTP === 'true';
  const tlsCertPath = env.PASSVAULT_SYNC_TLS_CERT_PATH?.trim() || null;
  const tlsKeyPath = env.PASSVAULT_SYNC_TLS_KEY_PATH?.trim() || null;

  if (Boolean(tlsCertPath) !== Boolean(tlsKeyPath)) {
    throw new Error('TLS requires both a certificate and a private key');
  }
  if (!allowInsecureHttp && (!tlsCertPath || !tlsKeyPath)) {
    throw new Error(
      'TLS is required by default. Provide PASSVAULT_SYNC_TLS_CERT_PATH and PASSVAULT_SYNC_TLS_KEY_PATH, ' +
        'or explicitly set PASSVAULT_SYNC_ALLOW_INSECURE_HTTP=true behind a TLS-terminating reverse proxy.',
    );
  }
  if (tlsCertPath && !fs.existsSync(tlsCertPath)) {
    throw new Error(`TLS certificate file not found: ${tlsCertPath}`);
  }
  if (tlsKeyPath && !fs.existsSync(tlsKeyPath)) {
    throw new Error(`TLS key file not found: ${tlsKeyPath}`);
  }

  const tokensFile = env.PASSVAULT_SYNC_TOKENS_FILE?.trim() || null;
  const tokensJson = env.PASSVAULT_SYNC_TOKENS_JSON?.trim() || null;

  return {
    host,
    port,
    dataDir,
    maxObjectBytes,
    maxHeadBytes,
    maxNamespaceBytes,
    maxConcurrentUploadBytes: parsePositiveInt(
      env.PASSVAULT_SYNC_MAX_CONCURRENT_UPLOAD_BYTES, uploadDefaults.maxConcurrentUploadBytes,
      1, Number.MAX_SAFE_INTEGER, 'PASSVAULT_SYNC_MAX_CONCURRENT_UPLOAD_BYTES',
    ),
    maxTenantUploadBytes: parsePositiveInt(
      env.PASSVAULT_SYNC_MAX_TENANT_UPLOAD_BYTES, uploadDefaults.maxTenantUploadBytes,
      1, Number.MAX_SAFE_INTEGER, 'PASSVAULT_SYNC_MAX_TENANT_UPLOAD_BYTES',
    ),
    maxInFlightUploads: parsePositiveInt(
      env.PASSVAULT_SYNC_MAX_IN_FLIGHT_UPLOADS, uploadDefaults.maxInFlightUploads,
      1, 10000, 'PASSVAULT_SYNC_MAX_IN_FLIGHT_UPLOADS',
    ),
    uploadTimeoutMs: parsePositiveInt(
      env.PASSVAULT_SYNC_UPLOAD_TIMEOUT_MS, uploadDefaults.uploadTimeoutMs,
      1, 600_000, 'PASSVAULT_SYNC_UPLOAD_TIMEOUT_MS',
    ),
    maxObjectsPerNamespace: parsePositiveInt(
      env.PASSVAULT_SYNC_MAX_OBJECTS_PER_NAMESPACE, 10000, 1, 10000000, 'PASSVAULT_SYNC_MAX_OBJECTS_PER_NAMESPACE',
    ),
    minObjectChargeBytes: parsePositiveInt(
      env.PASSVAULT_SYNC_MIN_OBJECT_CHARGE_BYTES, 4096, 1, 1048576, 'PASSVAULT_SYNC_MIN_OBJECT_CHARGE_BYTES',
    ),
    preAuthRateLimitPerMinute: parsePositiveInt(
      env.PASSVAULT_SYNC_PRE_AUTH_RATE_LIMIT_PER_MIN, 600, 1, 100000, 'PASSVAULT_SYNC_PRE_AUTH_RATE_LIMIT_PER_MIN',
    ),
    maxSourceIps: parsePositiveInt(
      env.PASSVAULT_SYNC_MAX_SOURCE_IPS, 10000, 1, 1000000, 'PASSVAULT_SYNC_MAX_SOURCE_IPS',
    ),
    rateLimitPerMinute,
    allowInsecureHttp,
    tlsCertPath,
    tlsKeyPath,
    tokensFile,
    tokensJson,
  };
}

function parsePositiveInt(raw, defaultValue, min, max, name) {
  if (raw === undefined || raw === null || String(raw).trim() === '') {
    return defaultValue;
  }
  const parsed = Number(String(raw).trim());
  if (!Number.isSafeInteger(parsed) || parsed < min || parsed > max) {
    throw new Error(`${name} must be an integer between ${min} and ${max}`);
  }
  return parsed;
}
