import { randomBytes } from 'node:crypto';

const EARTH_M = 6_371_000;
/** expires_at of permanent cameras (the largest valid JS date). */
export const FOREVER = 8_640_000_000_000_000;
export function distanceM(lat1, lon1, lat2, lon2) {
  const r = Math.PI / 180;
  const dLat = (lat2 - lat1) * r;
  const dLon = (lon2 - lon1) * r;
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.sin(dLon / 2) ** 2;
  return 2 * EARTH_M * Math.asin(Math.min(1, Math.sqrt(a)));
}

/** Signed distance in metres of (lat, lon) from (lat0, lon0) along compass bearing [bearing]. */
export function alongMetres(lat0, lon0, lat, lon, bearing) {
  const r = Math.PI / 180;
  const x = (lon - lon0) * 111_320 * Math.cos(lat0 * r);
  const y = (lat - lat0) * 111_320;
  return x * Math.sin(bearing * r) + y * Math.cos(bearing * r);
}

/** True when either direction is unknown or they differ by at most [maxDeg]. */
export function directionsAgree(a, b, maxDeg) {
  if (a === null || a === undefined || b === null || b === undefined) return true;
  const d = Math.abs(a - b) % 360;
  return Math.min(d, 360 - d) <= maxDeg;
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
   * Reports a camera. MOBILE cameras are temporary and public after MIN_CONFIRMATIONS; FIXED ones
   * are public at once and become permanent after FIXED_PERMANENT_CONFIRMATIONS. A report close to
   * an existing camera of the same type becomes a confirmation of it instead of a duplicate.
   */
  report(device, input) {
    return this.lock.run(() => this.db.tx(async (q) => {
      const now = this.now();
      const mobile = input.type === 'MOBILE';
      const radius = mobile ? this.config.mobileMergeDistanceM : this.config.mergeDistanceM;
      const box = bboxAround(input.lat, input.lon, radius * 2);
      const near = await q(`SELECT * FROM cameras WHERE deleted = 0 AND expires_at > $1 AND type = $6
                            AND lat BETWEEN $2 AND $3 AND lon BETWEEN $4 AND $5 FOR UPDATE`,
        [now, box.south, box.north, box.west, box.east, input.type]);
      const nearest = near
        .map((c) => ({ c, d: distanceM(c.lat, c.lon, input.lat, input.lon) }))
        .filter(({ c, d }) => d <= radius && (!mobile || directionsAgree(c.direction, input.direction, this.config.mobileMergeAngleDeg)))
        .sort((a, b) => a.d - b.d)[0];
      if (nearest) {
        let camera = nearest.c;
        if (mobile) camera = await this.recordReportPoint(q, camera, device, input);
        return { status: 'merged', camera: await this.applyVote(q, camera, device, true) };
      }
      const area = bboxAround(input.lat, input.lon, 5000);
      const recent = (await q(`SELECT COUNT(*)::int AS n FROM cameras WHERE verified = 0 AND created_at > $1
                               AND lat BETWEEN $2 AND $3 AND lon BETWEEN $4 AND $5`,
        [now - 3600_000, area.south, area.north, area.west, area.east]))[0].n;
      if (recent >= this.config.maxUnverifiedPerAreaHour) return { status: 'area_limit' };
      const ttl = input.type === 'FIXED' ? this.config.fixedPendingTtlMs : this.config.cameraTtlMs;
      const [camera] = await q(
        `INSERT INTO cameras(id, lat, lon, type, direction, speed_limit, reporter, created_at, expires_at, seq)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10) RETURNING *`,
        [randomBytes(12).toString('base64url'), input.lat, input.lon, input.type, input.direction, input.speedLimit,
          device.id, now, now + ttl, await this.seq(q)]);
      if (mobile) await q('INSERT INTO reports(camera_id, device_id, lat, lon, at, heading) VALUES ($1, $2, $3, $4, $5, $6)',
        [camera.id, device.id, input.lat, input.lon, now, input.heading ?? null]);
      return { status: 'created', camera: await this.applyVote(q, camera, device, true) };
    }));
  }

  /**
   * Stores where this driver saw the mobile camera and moves the camera to the point that comes
   * first along the route: the report furthest "upstream" in the direction of travel (the camera's
   * direction, or the reporting drivers' heading). Not the earliest in time.
   */
  async recordReportPoint(q, camera, device, input) {
    await q(`INSERT INTO reports(camera_id, device_id, lat, lon, at, heading) VALUES ($1, $2, $3, $4, $5, $6)
             ON CONFLICT (camera_id, device_id) DO UPDATE SET lat = EXCLUDED.lat, lon = EXCLUDED.lon, at = EXCLUDED.at, heading = EXCLUDED.heading`,
    [camera.id, device.id, input.lat, input.lon, this.now(), input.heading ?? null]);
    const points = await q('SELECT lat, lon, at, heading FROM reports WHERE camera_id = $1 ORDER BY at', [camera.id]);
    if (!points.length) return camera;
    let best;
    // Direction of travel: the camera's own, else the drivers' heading when they reported it.
    const travel = camera.direction ?? points.find((p) => p.heading !== null && p.heading !== undefined)?.heading;
    if (travel === null || travel === undefined) {
      best = points[0]; // no direction known at all: keep the first report
    } else {
      const along = (p) => alongMetres(camera.lat, camera.lon, p.lat, p.lon, travel);
      best = points.reduce((a, b) => (along(b) < along(a) ? b : a));
    }
    if (best.lat === camera.lat && best.lon === camera.lon) return camera;
    const [moved] = await q(`UPDATE cameras SET lat = $1, lon = $2, seq = nextval('camera_seq') WHERE id = $3 RETURNING *`,
      [best.lat, best.lon, camera.id]);
    return moved;
  }

  /**
   * "This OpenStreetMap camera does not exist": opens (or joins) a review of that OSM camera.
   * Other drivers passing it are then asked; enough "gone" answers hide it for everybody.
   */
  dispute(device, input) {
    return this.lock.run(() => this.db.tx(async (q) => {
      const now = this.now();
      let [camera] = await q('SELECT * FROM cameras WHERE osm_id = $1 AND deleted = 0 FOR UPDATE', [input.osmId]);
      let status = 'joined';
      if (!camera) {
        status = 'created';
        [camera] = await q(
          `INSERT INTO cameras(id, lat, lon, type, reporter, created_at, expires_at, seq, osm_id)
           VALUES ($1, $2, $3, 'OSM', $4, $5, $6, $7, $8) RETURNING *`,
          [randomBytes(12).toString('base64url'), input.lat, input.lon, device.id, now, now + this.config.fixedPendingTtlMs,
            await this.seq(q), input.osmId]);
      }
      if (this.config.disputeCountsAsDenial || camera.reporter !== device.id) camera = await this.applyVote(q, camera, device, false);
      return { status, camera };
    }));
  }

  vote(device, cameraId, present) {
    return this.lock.run(() => this.db.tx(async (q) => {
      const [camera] = await q('SELECT * FROM cameras WHERE id = $1 FOR UPDATE', [cameraId]);
      if (!camera || camera.deleted || camera.expires_at <= this.now()) return { status: 'gone' };
      // The reporter saying "it's gone" withdraws an unconfirmed report of their own.
      if (!present && camera.reporter === device.id && !camera.verified && camera.type !== 'OSM') {
        const [row] = await q('UPDATE cameras SET deleted = 1, seq = $1 WHERE id = $2 RETURNING *', [await this.seq(q), camera.id]);
        return { status: 'withdrawn', camera: row };
      }
      return { status: 'ok', camera: await this.applyVote(q, camera, device, present) };
    }));
  }

  /** Records the vote, recounts trusted votes and updates visibility, expiry and reputation. */
  async applyVote(q, camera, device, present) {
    const now = this.now();
    const c = this.config;
    await q(`INSERT INTO votes(camera_id, device_id, present, at) VALUES ($1, $2, $3, $4)
             ON CONFLICT (camera_id, device_id) DO UPDATE SET present = EXCLUDED.present, at = EXCLUDED.at`,
    [camera.id, device.id, present ? 1 : 0, now]);
    const votes = await q(
      `SELECT v.device_id, v.present, v.at, d.created_at, d.score, d.integrity
       FROM votes v JOIN devices d ON d.id = v.device_id WHERE v.camera_id = $1`, [camera.id]);
    const requireIntegrity = c.integrityMode === 'prefer';
    let yes = 0;
    let no = 0;
    let othersYes = 0;
    for (const v of votes) {
      const isReporter = v.device_id === camera.reporter;
      if (v.score < c.scoreTrusted || (requireIntegrity && v.integrity !== 1)) continue;
      // Other devices count only once older than MIN_DEVICE_AGE_MS; the reporter always counts.
      if (!isReporter && v.at - v.created_at < c.minDeviceAgeMs) continue;
      if (v.present) { yes += 1; if (!isReporter) othersYes += 1; } else no += 1;
    }
    const contested = no >= (camera.type === 'MOBILE' ? c.minDenials : c.hideDenials) && no > yes;
    let { expires_at: expires, verified, permanent, hidden, deleted } = camera;
    if (camera.type === 'MOBILE') {
      if (present) expires = Math.min(Math.max(expires, now + c.cameraTtlMs), camera.created_at + c.cameraMaxLifetimeMs);
      // Shown at once; confirmed (no longer asked about) after MIN_CONFIRMATIONS other drivers.
      if (othersYes >= c.minConfirmations) verified = 1;
      if (contested) deleted = 1;
    } else if (camera.type === 'FIXED') {
      if (othersYes >= c.fixedPermanentConfirmations) { permanent = 1; verified = 1; expires = FOREVER; }
      hidden = contested ? 1 : 0;
    } else { // OSM review
      hidden = contested ? 1 : 0;
      // Enough drivers saw the camera: close the review, the OSM camera stays.
      if (!hidden && othersYes >= c.fixedPermanentConfirmations) deleted = 1;
      expires = hidden ? FOREVER : camera.created_at + c.fixedPendingTtlMs;
    }

    const score = (delta, id) => q('UPDATE devices SET score = score + $1 WHERE id = $2', [delta, id]);
    const penaliseConfirmers = () => q(
      'UPDATE devices SET score = score - 1 WHERE id IN (SELECT device_id FROM votes WHERE camera_id = $1 AND present = 1 AND device_id <> $2)',
      [camera.id, camera.reporter]);
    if (camera.type === 'MOBILE') {
      if (!camera.verified && verified && !deleted) await score(1, camera.reporter);
      if (!camera.deleted && deleted) { await score(-2, camera.reporter); await penaliseConfirmers(); }
    } else if (camera.type === 'FIXED') {
      if (!camera.permanent && permanent && !hidden) await score(1, camera.reporter);
      if (!camera.hidden && hidden) { await score(-2, camera.reporter); await penaliseConfirmers(); }
    } else if (!camera.deleted && deleted) {
      await score(-1, camera.reporter); // the "does not exist" report was wrong
    }

    const changed = verified !== camera.verified || permanent !== camera.permanent || hidden !== camera.hidden
      || deleted !== camera.deleted || expires !== camera.expires_at || yes !== camera.confirmations || no !== camera.denials;
    const [row] = await q(
      `UPDATE cameras SET expires_at = $1, confirmations = $2, denials = $3, verified = $4, deleted = $5,
       permanent = $6, hidden = $7, seq = $8 WHERE id = $9 RETURNING *`,
      [expires, yes, no, verified, deleted, permanent, hidden, changed ? await this.seq(q) : camera.seq, camera.id]);
    return row;
  }
  async camera(id) { return (await this.db.query('SELECT * FROM cameras WHERE id = $1', [id]))[0]; }

  /** Changes since a cursor, for cameras visible to everybody (and deletions). */
  changes(since, box) {
    return this.lock.run(async () => {
      const size = this.config.syncPageSize;
      const rows = await this.db.query(
        `SELECT * FROM cameras WHERE seq > $1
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
      // On a first sync there is nothing to delete locally, so skip tombstones and hidden cameras
      // (but keep hidden OSM reviews: they tell the app to hide its own OSM camera).
      const cameras = rows.filter((r) => since > 0 || (!r.deleted && r.expires_at > now && (!r.hidden || r.type === 'OSM')));
      return { cameras, cursor, more };
    });
  }

  async pending(lat, lon) {
    const box = bboxAround(lat, lon, this.config.pendingRadiusM);
    return this.db.query(
      `SELECT * FROM cameras WHERE type = 'MOBILE' AND verified = 0 AND deleted = 0 AND expires_at > $1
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
      await q('DELETE FROM reports r WHERE NOT EXISTS (SELECT 1 FROM cameras c WHERE c.id = r.camera_id)');
      await q('DELETE FROM nonces WHERE at < $1', [now - 2 * this.config.clockSkewMs]);
      // Forget devices idle for a year, but keep penalised ones so a bad score sticks.
      await q('DELETE FROM devices WHERE last_seen < $1 AND score >= 0', [now - 365 * 86400_000]);
    }));
  }
}

export function publicCamera(c) {
  return {
    id: c.id, lat: c.lat, lon: c.lon, type: c.type, direction: c.direction, speedLimit: c.speed_limit,
    createdAt: c.created_at, expiresAt: c.expires_at, confirmations: c.confirmations, denials: c.denials,
    verified: c.verified === 1, permanent: c.permanent === 1, hidden: c.hidden === 1, osmId: c.osm_id ?? undefined,
    deleted: c.deleted === 1 || undefined,
  };
}
