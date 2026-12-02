// Road surface temperature near the driver, from Open-Meteo (free, no key, CC BY 4.0).
//
// Open-Meteo has no true road-surface reading. It gives `soil_temperature_0cm`: the model's
// temperature of the ground surface ("0 cm is the surface temperature on land"). On sunny days
// asphalt is warmer than that and on clear nights bridges are colder, so the app labels the
// value as an estimate.
//
// The free API is for non-commercial use, 10,000 calls a day. To stay far below that, values are
// cached per grid cell of GRID_DEG degrees (~11 km) for ROAD_TEMP_TTL_MS, concurrent requests for
// one cell share a single upstream call, and the server makes at most ROAD_TEMP_UPSTREAM_HOUR
// upstream calls per hour in total.

export const GRID_DEG = 0.1;
export const ATTRIBUTION = 'Weather data by Open-Meteo.com (CC BY 4.0)';

/** Centre of the grid cell that contains (lat, lon), rounded so it is a stable cache key. */
export function gridCell(lat, lon) {
  const c = (v) => Math.round((Math.floor(v / GRID_DEG) * GRID_DEG + GRID_DEG / 2) * 100) / 100;
  return { lat: c(lat), lon: c(lon), key: `${c(lat).toFixed(2)},${c(lon).toFixed(2)}` };
}

export function openMeteoUrl(base, cell) {
  return `${base}?latitude=${cell.lat}&longitude=${cell.lon}`
    + '&hourly=soil_temperature_0cm,temperature_2m&timeformat=unixtime&timezone=GMT&forecast_days=1&past_days=1';
}

/**
 * Value for `nowMs` from an Open-Meteo hourly response, interpolated between the two nearest hours.
 * Returns null when the response has no usable value around that time.
 */
export function pickHourly(json, nowMs) {
  const times = json?.hourly?.time;
  const surface = json?.hourly?.soil_temperature_0cm;
  const air = json?.hourly?.temperature_2m;
  if (!Array.isArray(times) || !Array.isArray(surface)) return null;
  const now = nowMs / 1000;
  const at = (series, i, j, f) => {
    const a = series?.[i]; const b = series?.[j];
    if (typeof a !== 'number' || typeof b !== 'number') return null;
    return Math.round((a + (b - a) * f) * 10) / 10;
  };
  for (let i = 0; i + 1 < times.length; i++) {
    if (times[i] <= now && now <= times[i + 1]) {
      const f = (now - times[i]) / (times[i + 1] - times[i]);
      const surfaceC = at(surface, i, i + 1, f);
      if (surfaceC === null) return null;
      return { surfaceC, airC: at(air, i, i + 1, f) };
    }
  }
  return null;
}

export class RoadTemperatureService {
  constructor({ config, now = () => Date.now(), fetchFn = globalThis.fetch, log = console }) {
    this.config = config;
    this.now = now;
    this.fetchFn = fetchFn;
    this.log = log;
    this.cache = new Map();     // key -> { surfaceC, airC, fetchedAt }
    this.inflight = new Map();  // key -> Promise
    this.upstreamCalls = [];    // timestamps of the last hour
  }

  /** Cached or fresh value for the cell around (lat, lon); null when no data can be had. */
  async get(lat, lon) {
    const cell = gridCell(lat, lon);
    const now = this.now();
    const cached = this.cache.get(cell.key);
    if (cached && now - cached.fetchedAt < this.config.roadTempTtlMs) return this.result(cell, cached);
    let pending = this.inflight.get(cell.key);
    if (!pending) {
      pending = this.fetchCell(cell).finally(() => this.inflight.delete(cell.key));
      this.inflight.set(cell.key, pending);
    }
    const fresh = await pending;
    if (fresh) return this.result(cell, fresh);
    // Upstream failed or budget spent: a somewhat older value is still better than nothing.
    if (cached && now - cached.fetchedAt < this.config.roadTempStaleMs) return this.result(cell, cached);
    return null;
  }

  result(cell, entry) {
    return {
      surfaceC: entry.surfaceC, airC: entry.airC, fetchedAt: entry.fetchedAt,
      cell: { lat: cell.lat, lon: cell.lon }, source: 'open-meteo', estimate: true, attribution: ATTRIBUTION,
    };
  }

  async fetchCell(cell) {
    const now = this.now();
    while (this.upstreamCalls.length && this.upstreamCalls[0] <= now - 3600_000) this.upstreamCalls.shift();
    if (this.upstreamCalls.length >= this.config.roadTempUpstreamPerHour) return null;
    this.upstreamCalls.push(now);
    try {
      const res = await this.fetchFn(openMeteoUrl(this.config.openMeteoUrl, cell), {
        headers: { 'user-agent': 'DriveGuard-server/0.2' },
        signal: AbortSignal.timeout(8000),
      });
      if (!res.ok) { this.log.warn?.(`open-meteo HTTP ${res.status}`); return null; }
      const value = pickHourly(await res.json(), this.now());
      if (!value) return null;
      const entry = { ...value, fetchedAt: this.now() };
      this.store(cell.key, entry);
      return entry;
    } catch (e) {
      this.log.warn?.(`open-meteo failed: ${e.message}`);
      return null;
    }
  }

  store(key, entry) {
    if (this.cache.size >= this.config.roadTempMaxCells && !this.cache.has(key)) {
      const limit = this.now() - this.config.roadTempStaleMs;
      for (const [k, v] of this.cache) if (v.fetchedAt < limit) this.cache.delete(k);
      if (this.cache.size >= this.config.roadTempMaxCells) this.cache.delete(this.cache.keys().next().value);
    }
    this.cache.set(key, entry);
  }
}
