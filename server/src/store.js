import { randomBytes } from 'node:crypto';

const EARTH_M = 6_371_000;
export function distanceM(lat1, lon1, lat2, lon2) {
  const r = Math.PI / 180;
  const dLat = (lat2 - lat1) * r;
  const dLon = (lon2 - lon1) * r;
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.sin(dLon / 2) ** 2;
  return 2 * EARTH_M * Math.asin(Math.min(1, Math.sqrt(a)));
}

export function bboxAround(lat, lon, radiusM) {
  const dLat = radiusM / 111_320;
  const dLon = radiusM / (111_320 * Math.max(0.1, Math.abs(Math.cos(lat * Math.PI / 180))));
  return { south: lat - dLat, north: lat + dLat, west: lon - dLon, east: lon + dLon };
}

/**
 * Serialises camera writes and change-feed reads inside this process. Sequence numbers are
 * allocated in a transaction; without this a feed read could return a cursor past a sequence
 * number that commits a moment later, and that change would be skipped. The API runs as a
 * single process, so an in-process lock is enough.
 */
class SerialLock {
  constructor() { this.tail = Promise.resolve(); }
  run(fn) {
    const result = this.tail.then(fn, fn);
    this.tail = result.catch(() => {});
    return result;
  }
}

/** Camera and device state in PostgreSQL. */
export class Store {
  constructor(db, config, now = () => Date.now()) {
    this.db = db;
    this.config = config;
    this.now = now;
    this.lock = new SerialLock();
  }

  async seq(q) { return (await q("SELECT nextval('camera_seq') AS seq"))[0].seq; }

  async device(id) { return (await this.db.query('SELECT * FROM devices WHERE id = $1', [id]))[0]; }

  isBanned(device) { return device.score <= this.config.scoreBan; }

  async registerDevice(id, der, ipHash, integrity) {
    const now = this.now();
    const inserted = await this.db.query(
      `INSERT INTO devices(id, public_key, created_at, last_seen, ip_hash, integrity) VALUES ($1, $2, $3, $3, $4, $5)
       ON CONFLICT (id) DO NOTHING RETURNING id`, [id, der, now, ipHash, integrity ? 1 : 0]);
    if (!inserted.length) await this.db.query('UPDATE devices SET last_seen = $1, integrity = GREATEST(integrity, $2) WHERE id = $3', [now, integrity ? 1 : 0, id]);
    return { created: inserted.length === 1, device: await this.device(id) };
  }

  /** Returns false if the nonce was already used (replay). */
  async useNonce(deviceId, nonce) {
    const rows = await this.db.query(
      'INSERT INTO nonces(device_id, nonce, at) VALUES ($1, $2, $3) ON CONFLICT DO NOTHING RETURNING 1 AS ok', [deviceId, nonce, this.now()]);
    return rows.length === 1;
  }

  async touch(deviceId) { await this.db.query('UPDATE devices SET last_seen = $1 WHERE id = $2', [this.now(), deviceId]); }

  async addScore(deviceId, delta) { await this.db.query('UPDATE devices SET score = score + $1 WHERE id = $2', [delta, deviceId]); }

  /**
   * Reports a temporary camera. A report close to an existing camera becomes a confirmation of
   * that camera instead of a duplicate.
   */
  report(device, input) {
    return this.lock.run(() => this.db.tx(async (q) => {
      const now = this.now();
      const box = bboxAround(input.lat, input.lon, this.config.mergeDistanceM * 2);
      const near = await q(`SELECT * FROM cameras WHERE deleted = 0 AND expires_at > $1
                            AND lat BETWEEN $2 AND $3 AND lon BETWEEN $4 AND $5 FOR UPDATE`,
        [now, box.south, box.north, box.west, box.east]);
      const nearest = near
        .map((c) => ({ c, d: distanceM(c.lat, c.lon, input.lat, input.lon) }))
        .filter(({ c, d }) => d <= this.config.mergeDistanceM && c.type === input.type)
        .sort((a, b) => a.d - b.d)[0];
      if (nearest) return { status: 'merged', camera: await this.applyVote(q, nearest.c, device, true) };

      const area = bboxAround(input.lat, input.lon, 5000);
      const recent = (await q(`SELECT COUNT(*)::int AS n FROM cameras WHERE verified = 0 AND created_at > $1
                               AND lat BETWEEN $2 AND $3 AND lon BETWEEN $4 AND $5`,
        [now - 3600_000, area.south, area.north, area.west, area.east]))[0].n;
      if (recent >= this.config.maxUnverifiedPerAreaHour) return { status: 'area_limit' };
      const [camera] = await q(
        `INSERT INTO cameras(id, lat, lon, type, direction, speed_limit, reporter, created_at, expires_at, seq)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10) RETURNING *`,
        [randomBytes(12).toString('base64url'), input.lat, input.lon, input.type, input.direction, input.speedLimit,
          device.id, now, now + this.config.cameraTtlMs, await this.seq(q)]);
      return { status: 'created', camera: await this.applyVote(q, camera, device, true) };
    }));
  }

  vote(device, cameraId, present) {
    return this.lock.run(() => this.db.tx(async (q) => {
      const [camera] = await q('SELECT * FROM cameras WHERE id = $1 FOR UPDATE', [cameraId]);
      if (!camera || camera.deleted || camera.expires_at <= this.now()) return { status: 'gone' };
      // The reporter saying "it's gone" withdraws an unconfirmed report.
      if (!present && camera.reporter === device.id && !camera.verified) {
        const [row] = await q('UPDATE cameras SET deleted = 1, seq = $1 WHERE id = $2 RETURNING *', [await this.seq(q), camera.id]);
        return { status: 'withdrawn', camera: row };
      }
      return { status: 'ok', camera: await this.applyVote(q, camera, device, present) };
    }));
  }

  /** Records the vote, recounts trusted votes and updates visibility, expiry and reputation. */
  async applyVote(q, camera, device, present) {
    const now = this.now();
    await q(`INSERT INTO votes(camera_id, device_id, present, at) VALUES ($1, $2, $3, $4)
             ON CONFLICT (camera_id, device_id) DO UPDATE SET present = EXCLUDED.present, at = EXCLUDED.at`,
    [camera.id, device.id, present ? 1 : 0, now]);
    const requireIntegrity = this.config.integrityMode === 'prefer';
    let confirmations = 0;
    let denials = 0;
    // Other devices count only when trusted and older than MIN_DEVICE_AGE_MS at vote time.
    const tally = await q(
      `SELECT v.present, COUNT(*)::int AS n FROM votes v JOIN devices d ON d.id = v.device_id
       WHERE v.camera_id = $1 AND v.device_id <> $2 AND d.score >= $3 AND v.at - d.created_at >= $4
         AND (NOT $5::boolean OR d.integrity = 1)
       GROUP BY v.present`,
      [camera.id, camera.reporter, this.config.scoreTrusted, this.config.minDeviceAgeMs, requireIntegrity]);
    for (const row of tally) { if (row.present) confirmations = row.n; else denials = row.n; }
    // The reporter counts once even while their device is young, so with the default
    // MIN_CONFIRMATIONS = 2 one independent confirmation makes the camera public.
    const [reporter] = await q(
      `SELECT d.score, d.integrity, v.present FROM devices d LEFT JOIN votes v ON v.device_id = d.id AND v.camera_id = $1
       WHERE d.id = $2`, [camera.id, camera.reporter]);
    if (reporter && reporter.present === 1 && reporter.score >= this.config.scoreTrusted
      && (!requireIntegrity || reporter.integrity === 1)) confirmations += 1;

    let expires = camera.expires_at;
    if (present) expires = Math.min(Math.max(expires, now + this.config.cameraTtlMs), camera.created_at + this.config.cameraMaxLifetimeMs);
    const wasVerified = camera.verified === 1;
    const verified = wasVerified || confirmations >= this.config.minConfirmations ? 1 : 0;
    const removed = denials >= this.config.minDenials && denials > confirmations ? 1 : 0;

    const score = (delta, id) => q('UPDATE devices SET score = score + $1 WHERE id = $2', [delta, id]);
    if (!wasVerified && verified && !removed) await score(1, camera.reporter);
    if (removed) {
      await score(-2, camera.reporter);
      await q('UPDATE devices SET score = score - 1 WHERE id IN (SELECT device_id FROM votes WHERE camera_id = $1 AND present = 1 AND device_id <> $2)',
        [camera.id, camera.reporter]);
    }
    const changed = verified !== camera.verified || removed || expires !== camera.expires_at
      || confirmations !== camera.confirmations || denials !== camera.denials;
    const [row] = await q(
      `UPDATE cameras SET expires_at = $1, confirmations = $2, denials = $3, verified = $4, deleted = $5, seq = $6
       WHERE id = $7 RETURNING *`,
      [expires, confirmations, denials, verified, removed, changed ? await this.seq(q) : camera.seq, camera.id]);
    return row;
  }

  async camera(id) { return (await this.db.query('SELECT * FROM cameras WHERE id = $1', [id]))[0]; }

  /** Changes since a cursor, for cameras visible to everybody (and deletions). */
  changes(since, box) {
    return this.lock.run(async () => {
      const size = this.config.syncPageSize;
      const rows = await this.db.query(
        `SELECT * FROM cameras WHERE seq > $1 AND (verified = 1 OR deleted = 1)
         AND lat BETWEEN $2 AND $3 AND lon BETWEEN $4 AND $5 ORDER BY seq LIMIT $6`,
        [since, box.south, box.north, box.west, box.east, size + 1]);
      const more = rows.length > size;
      if (more) rows.length = size;
      let cursor;
      if (more) cursor = rows[rows.length - 1].seq;
      else {
        const [s] = await this.db.query('SELECT last_value, is_called FROM camera_seq');
        cursor = Math.max(since, s.is_called ? s.last_value : 0);
      }
      const now = this.now();
      // On a first sync there is nothing to delete locally, so skip tombstones.
      const cameras = rows.filter((r) => since > 0 || (!r.deleted && r.expires_at > now));
      return { cameras, cursor, more };
    });
  }

  async pending(lat, lon) {
    const box = bboxAround(lat, lon, this.config.pendingRadiusM);
    return this.db.query(
      `SELECT * FROM cameras WHERE verified = 0 AND deleted = 0 AND expires_at > $1
       AND lat BETWEEN $2 AND $3 AND lon BETWEEN $4 AND $5 ORDER BY created_at DESC LIMIT 50`,
      [this.now(), box.south, box.north, box.west, box.east]);
  }

  /** Housekeeping: tombstone expired cameras, purge old tombstones, votes, nonces and idle devices. */
  maintain() {
    const now = this.now();
    return this.lock.run(() => this.db.tx(async (q) => {
      await q("UPDATE cameras SET deleted = 1, seq = nextval('camera_seq') WHERE deleted = 0 AND expires_at <= $1", [now]);
      await q('DELETE FROM cameras WHERE deleted = 1 AND expires_at < $1', [now - 3 * 86400_000]);
      await q('DELETE FROM votes v WHERE NOT EXISTS (SELECT 1 FROM cameras c WHERE c.id = v.camera_id)');
      await q('DELETE FROM nonces WHERE at < $1', [now - 2 * this.config.clockSkewMs]);
      // Forget devices idle for a year, but keep penalised ones so a bad score sticks.
      await q('DELETE FROM devices WHERE last_seen < $1 AND score >= 0', [now - 365 * 86400_000]);
    }));
  }
}

export function publicCamera(c) {
  return {
    id: c.id, lat: c.lat, lon: c.lon, type: c.type, direction: c.direction, speedLimit: c.speed_limit,
    createdAt: c.created_at, expiresAt: c.expires_at, confirmations: c.confirmations,
    verified: c.verified === 1, deleted: c.deleted === 1 || undefined,
  };
}
