import Database from 'better-sqlite3';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';

const SCHEMA = `
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS devices (
  id          TEXT PRIMARY KEY,          -- first 32 hex chars of sha256(public key)
  public_key  BLOB NOT NULL,             -- X.509 SubjectPublicKeyInfo, EC P-256
  created_at  INTEGER NOT NULL,
  last_seen   INTEGER NOT NULL,
  ip_hash     TEXT,                      -- salted hash, never the raw IP
  integrity   INTEGER NOT NULL DEFAULT 0,-- 1 = valid Play Integrity verdict seen
  score       INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS cameras (
  id            TEXT PRIMARY KEY,
  lat           REAL NOT NULL,
  lon           REAL NOT NULL,
  type          TEXT NOT NULL,
  direction     INTEGER,
  speed_limit   INTEGER,
  reporter      TEXT NOT NULL,
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL,
  confirmations INTEGER NOT NULL DEFAULT 0,
  denials       INTEGER NOT NULL DEFAULT 0,
  verified      INTEGER NOT NULL DEFAULT 0,
  deleted       INTEGER NOT NULL DEFAULT 0,
  seq           INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS cameras_seq ON cameras(seq);
CREATE INDEX IF NOT EXISTS cameras_geo ON cameras(lat, lon);
CREATE INDEX IF NOT EXISTS cameras_expires ON cameras(deleted, expires_at);
CREATE TABLE IF NOT EXISTS votes (
  camera_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  present   INTEGER NOT NULL,
  at        INTEGER NOT NULL,
  PRIMARY KEY (camera_id, device_id)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS nonces (
  device_id TEXT NOT NULL,
  nonce     TEXT NOT NULL,
  at        INTEGER NOT NULL,
  PRIMARY KEY (device_id, nonce)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS nonces_at ON nonces(at);
`;

export function openDatabase(dataDir, file = 'driveguard.sqlite') {
  let path = ':memory:';
  if (dataDir !== ':memory:') {
    mkdirSync(dataDir, { recursive: true });
    path = join(dataDir, file);
  }
  const db = new Database(path);
  db.pragma('journal_mode = WAL');
  db.pragma('synchronous = NORMAL');
  db.pragma('foreign_keys = ON');
  db.pragma('busy_timeout = 3000');
  db.exec(SCHEMA);
  db.prepare("INSERT OR IGNORE INTO meta(key, value) VALUES ('seq', '0')").run();
  return db;
}
