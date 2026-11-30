// pm2 start ecosystem.config.cjs && pm2 save
// Separate from Tidoryx: own directory (~/driveguard), own pm2 app, own port (3120), own SQLite file.
// Optional settings (INTEGRITY_MODE, GOOGLE_APPLICATION_CREDENTIALS, limits...) go in ./.env.
const { readFileSync, existsSync } = require('node:fs');
const env = {};
if (existsSync(`${__dirname}/.env`)) {
  for (const line of readFileSync(`${__dirname}/.env`, 'utf8').split('\n')) {
    const m = /^\s*([A-Z0-9_]+)\s*=\s*(.*)\s*$/.exec(line);
    if (m) env[m[1]] = m[2].replace(/^["']|["']$/g, '');
  }
}
module.exports = {
  apps: [{
    name: 'driveguard-api',
    script: 'src/server.js',
    cwd: __dirname,
    env: { NODE_ENV: 'production', PORT: '3120', HOST: '127.0.0.1', DATA_DIR: `${__dirname}/data`, ...env },
    max_memory_restart: '250M',
    time: true,
  }],
};
