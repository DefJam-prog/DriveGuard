// PostgreSQL access. Production uses node-postgres against the driveguard-postgres Docker
// container; tests use PGlite (PostgreSQL compiled to WebAssembly) with the same SQL.
//
// Both expose the same tiny interface:
//   db.query(sql, params) -> rows
//   db.tx(async (q) => ...) -> runs fn in one transaction, q(sql, params) -> rows
//   db.close()

const SCHEMA = `
CREATE TABLE IF NOT EXISTS devices (
  id          TEXT PRIMARY KEY,            -- first 32 hex chars of sha256(public key)
  public_key  BYTEA NOT NULL,              -- X.509 SubjectPublicKeyInfo, EC P-256
  created_at  BIGINT NOT NULL,
  last_seen   BIGINT NOT NULL,
  ip_hash     TEXT,                        -- salted hash, never the raw IP
  integrity   SMALLINT NOT NULL DEFAULT 0, -- 1 = valid Play Integrity verdict seen
  score       INTEGER NOT NULL DEFAULT 0
);
CREATE SEQUENCE IF NOT EXISTS camera_seq;
CREATE TABLE IF NOT EXISTS cameras (
  id            TEXT PRIMARY KEY,
  lat           DOUBLE PRECISION NOT NULL,
  lon           DOUBLE PRECISION NOT NULL,
  type          TEXT NOT NULL,
  direction     SMALLINT,
  speed_limit   SMALLINT,
  reporter      TEXT NOT NULL,
  created_at    BIGINT NOT NULL,
  expires_at    BIGINT NOT NULL,
  confirmations INTEGER NOT NULL DEFAULT 0,
  denials       INTEGER NOT NULL DEFAULT 0,
  verified      SMALLINT NOT NULL DEFAULT 0,
  deleted       SMALLINT NOT NULL DEFAULT 0,
  seq           BIGINT NOT NULL
);
-- v2: fixed cameras and "camera does not exist" reports.
--   type MOBILE | FIXED | OSM (OSM = a report about an OpenStreetMap camera, keyed by osm_id)
ALTER TABLE cameras ADD COLUMN IF NOT EXISTS osm_id BIGINT;
ALTER TABLE cameras ADD COLUMN IF NOT EXISTS permanent SMALLINT NOT NULL DEFAULT 0;
ALTER TABLE cameras ADD COLUMN IF NOT EXISTS hidden SMALLINT NOT NULL DEFAULT 0;
CREATE UNIQUE INDEX IF NOT EXISTS cameras_osm_open ON cameras(osm_id) WHERE osm_id IS NOT NULL AND deleted = 0;
CREATE INDEX IF NOT EXISTS cameras_seq ON cameras(seq);
-- v3: where each driver reported a mobile camera; its shown position is derived from these.
CREATE TABLE IF NOT EXISTS reports (
  camera_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  lat       DOUBLE PRECISION NOT NULL,
  lon       DOUBLE PRECISION NOT NULL,
  at        BIGINT NOT NULL,
  PRIMARY KEY (camera_id, device_id)
);
ALTER TABLE reports ADD COLUMN IF NOT EXISTS heading SMALLINT; -- driver's travel direction when reporting
CREATE INDEX IF NOT EXISTS cameras_geo ON cameras(lat, lon);
CREATE INDEX IF NOT EXISTS cameras_expires ON cameras(deleted, expires_at);
CREATE TABLE IF NOT EXISTS votes (
  camera_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  present   SMALLINT NOT NULL,
  at        BIGINT NOT NULL,
  PRIMARY KEY (camera_id, device_id)
);
CREATE TABLE IF NOT EXISTS nonces (
  device_id TEXT NOT NULL,
  nonce     TEXT NOT NULL,
  at        BIGINT NOT NULL,
  PRIMARY KEY (device_id, nonce)
);
CREATE INDEX IF NOT EXISTS nonces_at ON nonces(at);
`;

const INT8 = 20;

export async function openPostgres(connectionString) {
  const pg = (await import('pg')).default;
  // BIGINT columns hold millisecond timestamps and sequence numbers, all far below 2^53.
  pg.types.setTypeParser(INT8, Number);
  const pool = new pg.Pool({ connectionString, max: 10, idleTimeoutMillis: 30_000, statement_timeout: 5_000 });
  pool.on('error', (e) => console.error('postgres pool error', e.message));
  const db = {
    query: async (sql, params) => (await pool.query(sql, params)).rows,
    async tx(fn) {
      const client = await pool.connect();
      try {
        await client.query('BEGIN');
        const result = await fn(async (sql, params) => (await client.query(sql, params)).rows);
        await client.query('COMMIT');
        return result;
      } catch (e) {
        await client.query('ROLLBACK').catch(() => {});
        throw e;
      } finally {
        client.release();
      }
    },
    close: () => pool.end(),
  };
  await pool.query(SCHEMA);
  return db;
}

export async function openPglite() {
  const { PGlite } = await import('@electric-sql/pglite');
  const pg = new PGlite();
  const options = { parsers: { [INT8]: Number } };
  const wrap = (runner) => async (sql, params) => (await runner.query(sql, params, options)).rows;
  const db = {
    query: wrap(pg),
    tx: (fn) => pg.transaction((tx) => fn(wrap(tx))),
    close: () => pg.close(),
  };
  await pg.exec(SCHEMA);
  return db;
}
