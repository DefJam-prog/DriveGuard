import { createServer } from 'node:http';
import { createApp } from './app.js';
import { loadConfig } from './config.js';
import { openPostgres } from './db.js';
import { IntegrityVerifier } from './integrity.js';

const config = loadConfig();
if (!['off', 'prefer', 'strict'].includes(config.integrityMode)) throw new Error('INTEGRITY_MODE must be off, prefer or strict');
if (!config.databaseUrl) throw new Error('DATABASE_URL is not set (see .env)');
const db = await openPostgres(config.databaseUrl);
const app = createApp({ db, config, integrity: new IntegrityVerifier(config) });

const server = createServer({ maxHeaderSize: 8192 }, (req, res) => {
  app.handle(req, res).catch((e) => { console.error(e); res.destroy(); });
});
// Slow-client protection (nginx has its own timeouts in front of this).
server.headersTimeout = 10_000;
server.requestTimeout = 15_000;
server.keepAliveTimeout = 5_000;
server.maxRequestsPerSocket = 200;

const maintain = () => app.store.maintain().then(() => { app.limiter.sweep(); app.traffic.sweep(); }).catch((e) => console.error('maintenance failed', e));
const maintenance = setInterval(maintain, 60_000);
await maintain();

server.listen(config.port, config.host, () => {
  console.log(`driveguard-api listening on http://${config.host}:${config.port} (postgres, integrity: ${config.integrityMode}, traffic: ${config.trafficEnabled ? `on, ${config.trafficMasterDevices.size} master device(s)` : 'off'})`);
});

function shutdown() {
  clearInterval(maintenance);
  server.close(() => { db.close().finally(() => process.exit(0)); });
  setTimeout(() => process.exit(0), 5000).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
