import { createServer } from 'node:http';
import { createApp } from './app.js';
import { loadConfig } from './config.js';
import { openDatabase } from './db.js';
import { IntegrityVerifier } from './integrity.js';

const config = loadConfig();
if (!['off', 'prefer', 'strict'].includes(config.integrityMode)) throw new Error('INTEGRITY_MODE must be off, prefer or strict');
const db = openDatabase(config.dataDir);
const app = createApp({ db, config, integrity: new IntegrityVerifier(config) });

const server = createServer({ maxHeaderSize: 8192 }, (req, res) => {
  app.handle(req, res).catch((e) => { console.error(e); res.destroy(); });
});
// Slow-client protection (nginx has its own timeouts in front of this).
server.headersTimeout = 10_000;
server.requestTimeout = 15_000;
server.keepAliveTimeout = 5_000;
server.maxRequestsPerSocket = 200;

const maintenance = setInterval(() => {
  try { app.store.maintain(); app.limiter.sweep(); } catch (e) { console.error('maintenance failed', e); }
}, 60_000);
app.store.maintain();

server.listen(config.port, config.host, () => {
  console.log(`driveguard-api listening on http://${config.host}:${config.port} (integrity: ${config.integrityMode})`);
});

function shutdown() {
  clearInterval(maintenance);
  server.close(() => { db.close(); process.exit(0); });
  setTimeout(() => process.exit(0), 5000).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
