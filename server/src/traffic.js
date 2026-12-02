// Traffic jams (TEST MODE): phones report their speed, slow segments become a heatmap.
//
// Privacy by design:
//  - Everything lives in memory only. Samples older than TRAFFIC_WINDOW_MS are dropped and a
//    restart forgets everything, so no movement history is ever written to disk.
//  - Only aggregated grid segments are kept, never a device's track. A device's own latest
//    sample per segment is kept for the window to count distinct devices.
//  - The heatmap is served only to devices listed in TRAFFIC_MASTER_DEVICES (server config, not
//    app code). Every other device only receives warnings about jams ahead in its own direction.
//
// A "segment" is a grid cell of TRAFFIC_CELL_M metres plus one of 8 travel directions, so the
// two carriageways of a road are separate segments and oncoming traffic is never warned.
import { randomBytes } from 'node:crypto';
import { directionsAgree, distanceM } from './store.js';

const M_PER_DEG = 111_320;
const SECTORS = 8;

/** Speed (km/h) below which a sample counts as slow for the given posted limit. */
export function slowThresholdKmh(limitKmh, c) {
  if (!Number.isFinite(limitKmh) || limitKmh <= 0) return c.trafficFallbackKmh;
  return Math.min(c.trafficSlowMaxKmh, Math.max(c.trafficSlowMinKmh, Math.round(limitKmh * c.trafficSlowRatio)));
}

/** Compass bearing in degrees [0, 360) from point 1 to point 2. */
export function bearingDeg(lat1, lon1, lat2, lon2) {
  const r = Math.PI / 180;
  const y = Math.sin((lon2 - lon1) * r) * Math.cos(lat2 * r);
  const x = Math.cos(lat1 * r) * Math.sin(lat2 * r) - Math.sin(lat1 * r) * Math.cos(lat2 * r) * Math.cos((lon2 - lon1) * r);
  return ((Math.atan2(y, x) / r) + 360) % 360;
}

export const angleDiff = (a, b) => { const d = Math.abs(a - b) % 360; return Math.min(d, 360 - d); };

export function sectorOf(heading) { return Math.round(heading / (360 / SECTORS)) % SECTORS; }

/** Grid cell of about [cellM] metres; the longitude step uses the cell row's latitude. */
export function cellOf(lat, lon, cellM) {
  const row = Math.floor((lat * M_PER_DEG) / cellM);
  const rowLat = ((row + 0.5) * cellM) / M_PER_DEG;
  const lonStep = cellM / (M_PER_DEG * Math.max(0.1, Math.cos(rowLat * Math.PI / 180)));
  const col = Math.floor(lon / lonStep);
  return { row, col, lat: rowLat, lon: (col + 0.5) * lonStep };
}

function circularMean(degrees) {
  let x = 0;
  let y = 0;
  for (const d of degrees) { x += Math.cos(d * Math.PI / 180); y += Math.sin(d * Math.PI / 180); }
  return Math.round(((Math.atan2(y, x) * 180 / Math.PI) + 360) % 360) % 360;
}

export class TrafficStore {
  constructor(config, now = () => Date.now()) {
    this.c = config;
    this.now = now;
    /** key -> { key, lat, lon, sector, samples: Map(deviceId -> sample), jam } */
    this.segments = new Map();
    /** deviceId -> Map(jamId -> { key, at }) : jams this device was warned about. */
    this.warned = new Map();
  }

  isMaster(deviceId) { return this.c.trafficMasterDevices.has(deviceId); }

  /**
   * Records one sample and returns what this device should be told:
   *   warnings: jams ahead in the same direction within TRAFFIC_WARN_RADIUS_M (nearest first)
   *   cleared:  jams it was warned about that have dissolved ("all clear")
   */
  ingest(deviceId, s, { record = true } = {}) {
    const now = this.now();
    const threshold = slowThresholdKmh(s.limitKmh, this.c);
    if (record && s.heading !== null && s.heading !== undefined) {
      const sector = sectorOf(s.heading);
      const cell = cellOf(s.lat, s.lon, this.c.trafficCellM);
      const key = `${cell.row}:${cell.col}:${sector}`;
      let seg = this.segments.get(key);
      if (!seg) {
        if (this.segments.size >= this.c.trafficMaxSegments) this.sweep();
        if (this.segments.size >= this.c.trafficMaxSegments) return { warnings: [], cleared: [] };
        seg = { key, lat: cell.lat, lon: cell.lon, sector, samples: new Map(), jam: null };
        this.segments.set(key, seg);
      }
      seg.samples.set(deviceId, {
        lat: s.lat, lon: s.lon, heading: s.heading, speedKmh: s.speedKmh, thresholdKmh: threshold,
        slow: s.speedKmh < threshold, at: now,
      });
      this.evaluate(seg, now);
    }
    return this.notify(deviceId, s, now);
  }

  /** Updates a segment's jam state from its fresh samples. */
  evaluate(seg, now) {
    const c = this.c;
    for (const [id, x] of seg.samples) if (x.at <= now - c.trafficWindowMs) seg.samples.delete(id);
    const fresh = [...seg.samples.values()];
    const slow = fresh.filter((x) => x.slow);
    const share = fresh.length ? slow.length / fresh.length : 0;
    const lastSlowAt = slow.reduce((m, x) => Math.max(m, x.at), seg.jam?.lastSlowAt ?? 0);
    const lastFastAt = fresh.filter((x) => !x.slow).reduce((m, x) => Math.max(m, x.at), 0);
    const jammed = slow.length >= c.trafficMinDevices && share >= c.trafficSlowShare;

    if (jammed) {
      const stats = {
        lat: slow.reduce((a, x) => a + x.lat, 0) / slow.length,
        lon: slow.reduce((a, x) => a + x.lon, 0) / slow.length,
        heading: circularMean(slow.map((x) => x.heading)),
        avgSpeedKmh: Math.round(slow.reduce((a, x) => a + x.speedKmh, 0) / slow.length),
        thresholdKmh: Math.round(slow.reduce((a, x) => a + x.thresholdKmh, 0) / slow.length),
        devices: slow.length,
      };
      if (!seg.jam || seg.jam.status !== 'jam') {
        // A fading jam that comes back keeps its id, so warned drivers are not warned twice.
        seg.jam = { id: seg.jam?.id ?? randomBytes(9).toString('base64url'), since: seg.jam?.since ?? now, status: 'jam', clearedAt: null };
      }
      Object.assign(seg.jam, stats, { lastSlowAt });
      return;
    }
    if (seg.jam?.status === 'jam') {
      // Cleared when a car got through at normal speed after the last slow report, or when no
      // slow report arrived for TRAFFIC_JAM_TTL_MS (nobody is there to tell us).
      const recovered = lastFastAt > 0 && (slow.length === 0 || lastFastAt > seg.jam.lastSlowAt);
      const silent = now - seg.jam.lastSlowAt >= c.trafficJamTtlMs;
      if (recovered || silent) { seg.jam.status = 'fading'; seg.jam.clearedAt = now; }
      return;
    }
    if (seg.jam?.status === 'fading' && now - seg.jam.clearedAt >= c.trafficFadeMs) seg.jam = null;
  }

  /** Re-evaluates every segment (time passing alone can clear or fade a jam) and drops empty ones. */
  sweep() {
    const now = this.now();
    for (const [key, seg] of this.segments) {
      this.evaluate(seg, now);
      if (!seg.samples.size && !seg.jam) this.segments.delete(key);
    }
    for (const [deviceId, map] of this.warned) {
      for (const [jamId, w] of map) if (w.at <= now - this.c.trafficWarnedTtlMs) map.delete(jamId);
      if (!map.size) this.warned.delete(deviceId);
    }
  }

  jamById(key, jamId) {
    const seg = this.segments.get(key);
    if (seg) this.evaluate(seg, this.now());
    return seg?.jam?.id === jamId ? seg.jam : null;
  }

  notify(deviceId, s, now) {
    const c = this.c;
    const warnings = [];
    const heading = s.heading;
    if (heading !== null && heading !== undefined) {
      const dLat = c.trafficWarnRadiusM / M_PER_DEG;
      const dLon = c.trafficWarnRadiusM / (M_PER_DEG * Math.max(0.1, Math.cos(s.lat * Math.PI / 180)));
      for (const seg of this.segments.values()) {
        if (Math.abs(seg.lat - s.lat) > dLat * 1.5 || Math.abs(seg.lon - s.lon) > dLon * 1.5) continue;
        this.evaluate(seg, now);
        const jam = seg.jam;
        if (!jam || jam.status !== 'jam') continue;
        // Same direction only: the jam's travel direction must match the driver's.
        if (!directionsAgree(jam.heading, heading, c.trafficDirectionToleranceDeg)) continue;
        const d = distanceM(s.lat, s.lon, jam.lat, jam.lon);
        if (d > c.trafficWarnRadiusM) continue;
        // Ahead of the driver (a driver already inside the jam is not warned about it).
        if (d < c.trafficCellM / 2) continue;
        if (angleDiff(bearingDeg(s.lat, s.lon, jam.lat, jam.lon), heading) > c.trafficAheadAngleDeg) continue;
        warnings.push({
          id: jam.id, lat: jam.lat, lon: jam.lon, heading: jam.heading, distanceM: Math.round(d),
          avgSpeedKmh: jam.avgSpeedKmh, thresholdKmh: jam.thresholdKmh, devices: jam.devices, since: jam.since, key: seg.key,
        });
      }
    }
    warnings.sort((a, b) => a.distanceM - b.distanceM);
    let mine = this.warned.get(deviceId);
    const cleared = [];
    if (mine) {
      for (const [jamId, w] of mine) {
        const jam = this.jamById(w.key, jamId);
        if (!jam || jam.status !== 'jam') { cleared.push(jamId); mine.delete(jamId); continue; }
        // Passed or left behind: forget it silently, there is nothing to clear for this driver.
        if (!warnings.some((x) => x.id === jamId) && distanceM(s.lat, s.lon, jam.lat, jam.lon) > c.trafficRearmDistanceM) mine.delete(jamId);
      }
    }
    const shown = warnings.slice(0, c.trafficMaxWarnings);
    if (shown.length) {
      if (!mine) { mine = new Map(); this.warned.set(deviceId, mine); }
      for (const w of shown) mine.set(w.id, { key: w.key, at: now });
    }
    return { warnings: shown.map(({ key, ...rest }) => rest), cleared };
  }

  /**
   * Heatmap for a master device: every segment with fresh samples (or a fading jam) inside the box.
   * intensity 0..1: how slow the segment is relative to its threshold; a fading jam decays to 0.
   */
  heatmap(box) {
    const now = this.now();
    const c = this.c;
    const cells = [];
    for (const seg of this.segments.values()) {
      if (seg.lat < box.south || seg.lat > box.north || seg.lon < box.west || seg.lon > box.east) continue;
      this.evaluate(seg, now);
      const fresh = [...seg.samples.values()];
      const jam = seg.jam;
      if (!fresh.length && !jam) continue;
      if (fresh.length < c.trafficHeatmapMinDevices && !jam) continue;
      const slow = fresh.filter((x) => x.slow).length;
      const avg = fresh.length ? Math.round(fresh.reduce((a, x) => a + x.speedKmh, 0) / fresh.length) : jam.avgSpeedKmh;
      const threshold = fresh.length ? Math.round(fresh.reduce((a, x) => a + x.thresholdKmh, 0) / fresh.length) : jam.thresholdKmh;
      let intensity = fresh.length ? Math.max(0, Math.min(1, 1 - avg / Math.max(1, threshold * 2))) : 0;
      if (jam?.status === 'jam') intensity = Math.max(intensity, 0.6);
      if (jam?.status === 'fading') intensity = Math.max(0, (jam.lastIntensity ?? 0.6) * (1 - (now - jam.clearedAt) / c.trafficFadeMs));
      if (jam?.status === 'jam') jam.lastIntensity = intensity;
      cells.push({
        lat: seg.lat, lon: seg.lon, heading: jam?.heading ?? circularMean(fresh.map((x) => x.heading)),
        devices: fresh.length, slowDevices: slow, avgSpeedKmh: avg, thresholdKmh: threshold,
        status: jam?.status ?? (slow ? 'slow' : 'free'), intensity: Math.round(intensity * 100) / 100,
      });
    }
    return cells.slice(0, c.trafficHeatmapMaxCells);
  }
}
