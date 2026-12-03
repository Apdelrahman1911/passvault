import { loadConfig } from './config.js';
import { TokenAuthenticator } from './auth.js';
import { SyncStorage } from './storage.js';
import { createSyncServer } from './server.js';

const config = loadConfig();
const authenticator = TokenAuthenticator.fromConfig(config);
const storage = new SyncStorage(config.dataDir, config);
const server = createSyncServer({ config, authenticator, storage });

server.on('request', (_req, res) => {
  const start = Date.now();
  res.once('finish', () => console.log(JSON.stringify({
    event: 'request', status: res.statusCode, durationMs: Date.now() - start,
  })));
});

const activated = process.env.LISTEN_PID === String(process.pid) && process.env.LISTEN_FDS === '1';
server.listen(activated ? { fd: 3 } : { port: config.port, host: config.host }, () => {
  const scheme = config.tlsCertPath ? 'https' : 'http';
  console.log(JSON.stringify({ event: 'listening', scheme, port: config.port }));
});

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    server.close(() => process.exit(0));
  });
}
