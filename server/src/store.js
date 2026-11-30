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

/** Camera and device state. All mutating methods run inside a SQLite transaction. */
export class Store {
  constructor(db, config, now = () => Date.now()) {
    this.db = db;
    this.config = config;
    this.now = now;
    const p = (sql) => db.prepare(sql);
    this.q = {
      nextSeq: p("UPDATE meta SET value = CAST(value AS INTEGER) + 1 WHERE key = 'seq' RETURNING CAST(value AS INTEGER) AS seq"),
      device: p('SELECT * FROM devices WHERE id = ?'),
      insertDevice: p('INSERT INTO devices(id, public_key, created_at, last_seen, ip_hash, integrity) VALUES (?, ?, ?, ?, ?, ?)'),
      touchDevice: p('UPDATE devices SET last_seen = ?, integrity = MAX(integrity, ?) WHERE id = ?'),
      score: p('UPDATE devices SET score = score + ? WHERE id = ?'),
      useNonce: p('INSERT OR IGNORE INTO nonces(device_id, nonce, at) VALUES (?, ?, ?)'),
      purgeNonces: p('DELETE FROM nonces WHERE at < ?'),
      camera: p('SELECT * FROM cameras WHERE id = ?'),
      near: p('SELECT * FROM cameras WHERE deleted = 0 AND expires_at > ? AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?'),
      recentUnverifiedNear: p('SELECT COUNT(*) AS n FROM cameras WHERE verified = 0 AND created_at > ? AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?'),
      insertCamera: p(`INSERT INTO cameras(id, lat, lon, type, direction, speed_limit, reporter, created_at, expires_at, seq)
                       VALUES (@id, @lat, @lon, @type, @direction, @speed_limit, @reporter, @created_at, @expires_at, @seq)`),
      updateCamera: p(`UPDATE cameras SET expires_at = @expires_at, confirmations = @confirmations, denials = @denials,
                       verified = @verified, deleted = @deleted, seq = @seq WHERE id = @id`),
      vote: p('SELECT * FROM votes WHERE camera_id = ? AND device_id = ?'),
      upsertVote: p(`INSERT INTO votes(camera_id, device_id, present, at) VALUES (?, ?, ?, ?)
                     ON CONFLICT(camera_id, device_id) DO UPDATE SET present = excluded.present, at = excluded.at`),
      tally: p(`SELECT v.present AS present, COUNT(*) AS n FROM votes v JOIN devices d ON d.id = v.device_id
                WHERE v.camera_id = ? AND v.device_id != ? AND d.score >= ? AND v.at - d.created_at >= ? AND (? = 0 OR d.integrity = 1)
                GROUP BY v.present`),
      voters: p('SELECT device_id, present FROM votes WHERE camera_id = ?'),
      changes: p(`SELECT * FROM cameras WHERE seq > ? AND (verified = 1 OR deleted = 1)
                  AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ? ORDER BY seq LIMIT ?`),
      maxSeq: p("SELECT CAST(value AS INTEGER) AS seq FROM meta WHERE key = 'seq'"),
      pending: p(`SELECT * FROM cameras WHERE verified = 0 AND deleted = 0 AND expires_at > ?
                  AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ? ORDER BY created_at DESC LIMIT 50`),
      expired: p('SELECT id FROM cameras WHERE deleted = 0 AND expires_at <= ?'),
      markDeleted: p('UPDATE cameras SET deleted = 1, seq = ? WHERE id = ?'),
      purgeCameras: p('DELETE FROM cameras WHERE deleted = 1 AND expires_at < ?'),
      purgeVotes: p('DELETE FROM votes WHERE camera_id NOT IN (SELECT id FROM cameras)'),
      purgeDevices: p('DELETE FROM devices WHERE last_seen < ? AND score >= 0'),
    };
  }

  seq() { return this.q.nextSeq.get().seq; }

  device(id) { return this.q.device.get(id); }

  isBanned(device) { return device.score <= this.config.scoreBan; }

  registerDevice(id, der, ipHash, integrity) {
    const now = this.now();
    const existing = this.q.device.get(id);
    if (existing) {
      this.q.touchDevice.run(now, integrity ? 1 : 0, id);
      return { created: false, device: this.q.device.get(id) };
    }
    this.q.insertDevice.run(id, der, now, now, ipHash, integrity ? 1 : 0);
    return { created: true, device: this.q.device.get(id) };
  }

  /** Returns false if the nonce was already used (replay). */
  useNonce(deviceId, nonce) {
    return this.q.useNonce.run(deviceId, nonce, this.now()).changes === 1;
  }

  touch(deviceId) { this.q.touchDevice.run(this.now(), 0, deviceId); }

  /**
   * Reports a temporary camera. A report close to an existing camera becomes a confirmation of
   * that camera instead of a duplicate.
   */
  report(device, input) {
    return this.db.transaction(() => {
      const now = this.now();
      const box = bboxAround(input.lat, input.lon, this.config.mergeDistanceM * 2);
      const nearest = this.q.near.all(now, box.south, box.north, box.west, box.east)
        .map((c) => ({ c, d: distanceM(c.lat, c.lon, input.lat, input.lon) }))
        .filter(({ c, d }) => d <= this.config.mergeDistanceM && c.type === input.type)
        .sort((a, b) => a.d - b.d)[0];
      if (nearest) {
        const camera = this.applyVote(nearest.c, device, true);
        return { status: 'merged', camera };
      }
      const area = bboxAround(input.lat, input.lon, 5000);
      const recent = this.q.recentUnverifiedNear.get(now - 3600_000, area.south, area.north, area.west, area.east).n;
      if (recent >= this.config.maxUnverifiedPerAreaHour) return { status: 'area_limit' };
      const row = {
        id: randomBytes(12).toString('base64url'), lat: input.lat, lon: input.lon, type: input.type,
        direction: input.direction, speed_limit: input.speedLimit, reporter: device.id,
        created_at: now, expires_at: now + this.config.cameraTtlMs, seq: this.seq(),
      };
      this.q.insertCamera.run(row);
      const camera = this.applyVote(this.q.camera.get(row.id), device, true);
      return { status: 'created', camera };
    })();
  }

  vote(device, cameraId, present) {
    return this.db.transaction(() => {
      const camera = this.q.camera.get(cameraId);
      if (!camera || camera.deleted || camera.expires_at <= this.now()) return { status: 'gone' };
      // The reporter saying "it's gone" withdraws an unconfirmed report.
      if (!present && camera.reporter === device.id && !camera.verified) {
        this.q.markDeleted.run(this.seq(), camera.id);
        return { status: 'withdrawn', camera: this.q.camera.get(camera.id) };
      }
      return { status: 'ok', camera: this.applyVote(camera, device, present) };
    })();
  }

  /** Records the vote, recounts trusted votes and updates visibility, expiry and reputation. */
  applyVote(camera, device, present) {
    const now = this.now();
    this.q.upsertVote.run(camera.id, device.id, present ? 1 : 0, now);
    const requireIntegrity = this.config.integrityMode === 'prefer' ? 1 : 0;
    let confirmations = 0;
    let denials = 0;
    // Other devices count only when trusted and older than MIN_DEVICE_AGE_MS at vote time.
    for (const row of this.q.tally.all(camera.id, camera.reporter, this.config.scoreTrusted, this.config.minDeviceAgeMs, requireIntegrity)) {
      if (row.present) confirmations = row.n; else denials = row.n;
    }
    // The reporter counts once even while their device is young, so with the default
    // MIN_CONFIRMATIONS = 2 one independent confirmation makes the camera public.
    const reporter = this.q.device.get(camera.reporter);
    const reporterVote = this.q.vote.get(camera.id, camera.reporter);
    if (reporter && reporterVote?.present === 1 && reporter.score >= this.config.scoreTrusted
      && (!requireIntegrity || reporter.integrity === 1)) confirmations += 1;

    let expires = camera.expires_at;
    if (present) expires = Math.min(Math.max(expires, now + this.config.cameraTtlMs), camera.created_at + this.config.cameraMaxLifetimeMs);
    const wasVerified = camera.verified === 1;
    const verified = wasVerified || confirmations >= this.config.minConfirmations ? 1 : 0;
    const removed = denials >= this.config.minDenials && denials > confirmations ? 1 : 0;

    if (!wasVerified && verified && !removed) this.q.score.run(1, camera.reporter);
    if (removed) {
      this.q.score.run(-2, camera.reporter);
      for (const v of this.q.voters.all(camera.id)) if (v.present && v.device_id !== camera.reporter) this.q.score.run(-1, v.device_id);
    }
    const changed = verified !== camera.verified || removed || expires !== camera.expires_at
      || confirmations !== camera.confirmations || denials !== camera.denials;
    this.q.updateCamera.run({
      id: camera.id, expires_at: expires, confirmations, denials, verified, deleted: removed,
      seq: changed ? this.seq() : camera.seq,
    });
    return this.q.camera.get(camera.id);
  }

  camera(id) { return this.q.camera.get(id); }

  /** Changes since a cursor, for cameras visible to everybody (and deletions). */
  changes(since, box) {
    const rows = this.q.changes.all(since, box.south, box.north, box.west, box.east, this.config.syncPageSize + 1);
    const more = rows.length > this.config.syncPageSize;
    if (more) rows.length = this.config.syncPageSize;
    const now = this.now();
    const cursor = more ? rows[rows.length - 1].seq : this.q.maxSeq.get().seq;
    // On a first sync there is nothing to delete locally, so skip tombstones.
    const cameras = rows.filter((r) => since > 0 || (!r.deleted && r.expires_at > now));
    return { cameras, cursor, more };
  }

  pending(lat, lon) {
    const box = bboxAround(lat, lon, this.config.pendingRadiusM);
    return this.q.pending.all(this.now(), box.south, box.north, box.west, box.east);
  }

  /** Housekeeping: tombstone expired cameras, purge old tombstones, votes, nonces and idle devices. */
  maintain() {
    const now = this.now();
    this.db.transaction(() => {
      for (const { id } of this.q.expired.all(now)) this.q.markDeleted.run(this.seq(), id);
      this.q.purgeCameras.run(now - 3 * 86400_000);
      this.q.purgeVotes.run();
      this.q.purgeNonces.run(now - 2 * this.config.clockSkewMs);
      // Forget devices idle for a year, but keep penalised ones so a bad score sticks.
      this.q.purgeDevices.run(now - 365 * 86400_000);
    })();
  }
}

export function publicCamera(c) {
  return {
    id: c.id, lat: c.lat, lon: c.lon, type: c.type, direction: c.direction, speedLimit: c.speed_limit,
    createdAt: c.created_at, expiresAt: c.expires_at, confirmations: c.confirmations,
    verified: c.verified === 1, deleted: c.deleted === 1 || undefined,
  };
}
