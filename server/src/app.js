import { createHash, randomBytes } from 'node:crypto';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  DEVICE_ID_RE, NONCE_RE, canonicalString, deviceIdFor, integrityNonceFor, parsePublicKey, verifySignature,
} from './auth.js';
import { RateLimiter } from './ratelimit.js';
import { RoadTemperatureService } from './roadtemp.js';
import { Store, distanceM, publicCamera } from './store.js';
import { TrafficStore } from './traffic.js';

class HttpError extends Error {
  constructor(status, code, extra = {}) { super(code); this.status = status; this.code = code; this.extra = extra; }
}

const isNum = (v) => typeof v === 'number' && Number.isFinite(v);
const lat = (v) => isNum(v) && v >= -90 && v <= 90;
const lon = (v) => isNum(v) && v >= -180 && v <= 180;
const optInt = (v, min, max) => v === undefined || v === null || (Number.isInteger(v) && v >= min && v <= max);

function loadSalt(dataDir) {
  if (dataDir === ':memory:') return randomBytes(32);
  const file = join(dataDir, 'ip-salt');
  if (!existsSync(file)) writeFileSync(file, randomBytes(32).toString('hex'), { mode: 0o600 });
  return Buffer.from(readFileSync(file, 'utf8').trim(), 'hex');
}

export function createApp({ db, config, integrity, now = () => Date.now(), log = console, fetchFn = globalThis.fetch }) {
  const store = new Store(db, config, now);
  const roadTemp = new RoadTemperatureService({ config, now, fetchFn, log });
  const traffic = new TrafficStore(config, now);
  const limiter = new RateLimiter(now);
  const salt = loadSalt(config.dataDir);
  const ipHash = (ip) => createHash('sha256').update(salt).update(ip).digest('hex').slice(0, 32);

  const limit = (key, rule) => {
    const retry = limiter.take(key, rule);
    if (retry) throw new HttpError(429, 'rate_limited', { retryAfter: retry });
  };

  function clientIp(req) {
    const remote = req.socket.remoteAddress || '';
    const loopback = remote === '127.0.0.1' || remote === '::1' || remote === '::ffff:127.0.0.1';
    const forwarded = req.headers['x-real-ip'];
    // Only nginx on this machine may tell us the client address.
    if (loopback && typeof forwarded === 'string' && forwarded.length <= 45) return forwarded;
    return remote;
  }

  async function readBody(req) {
    const declared = Number(req.headers['content-length'] || 0);
    if (declared > config.maxBodyBytes) throw new HttpError(413, 'too_large');
    const chunks = [];
    let size = 0;
    for await (const chunk of req) {
      size += chunk.length;
      if (size > config.maxBodyBytes) throw new HttpError(413, 'too_large');
      chunks.push(chunk);
    }
    return Buffer.concat(chunks);
  }

  function parseJson(body) {
    if (!body.length) return {};
    try {
      const value = JSON.parse(body.toString('utf8'));
      if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error();
      return value;
    } catch { throw new HttpError(400, 'bad_json'); }
  }

  /** Checks the signature headers. `spki` is given for registration, otherwise looked up. */
  async function authenticate(req, url, body, spki) {
    const id = req.headers['x-dg-device'];
    const ts = Number(req.headers['x-dg-time']);
    const nonce = req.headers['x-dg-nonce'];
    const signature = req.headers['x-dg-signature'];
    if (typeof id !== 'string' || !DEVICE_ID_RE.test(id) || typeof nonce !== 'string' || !NONCE_RE.test(nonce)
      || !Number.isFinite(ts) || typeof signature !== 'string') throw new HttpError(401, 'bad_signature');
    if (Math.abs(now() - ts) > config.clockSkewMs) throw new HttpError(401, 'clock_skew', { serverTime: now() });
    let device = null;
    if (spki) {
      if (deviceIdFor(spki) !== id) throw new HttpError(401, 'bad_signature');
    } else {
      device = await store.device(id);
      if (!device) throw new HttpError(401, 'unregistered');
      spki = Buffer.from(device.public_key);
    }
    const message = canonicalString(req.method, url.pathname + url.search, req.headers['x-dg-time'], nonce, body);
    if (!verifySignature(spki, message, signature)) throw new HttpError(401, 'bad_signature');
    if (!(await store.useNonce(id, nonce))) throw new HttpError(401, 'replay');
    return { id, device };
  }

  function readCoords(body, latKey, lonKey) {
    if (!lat(body[latKey]) || !lon(body[lonKey])) throw new HttpError(400, 'bad_coordinates');
    return [body[latKey], body[lonKey]];
  }

  async function register(req, url, ip) {
    limit(`reg-h:${ip}`, config.limits.registerIpHour);
    limit(`reg-d:${ip}`, config.limits.registerIpDay);
    const raw = await readBody(req);
    const body = parseJson(raw);
    let key;
    try { key = parsePublicKey(body.publicKey); } catch { throw new HttpError(400, 'bad_public_key'); }
    const { id } = await authenticate(req, url, raw, key.der);
    let verified = false;
    if (integrity?.enabled && body.integrityToken) {
      try {
        const result = await integrity.verify(body.integrityToken, integrityNonceFor(key.der));
        verified = result.ok;
        if (!result.ok) log.warn?.(`integrity rejected for ${id}: ${result.reason}`);
      } catch (e) {
        log.error?.(`integrity check failed: ${e.message}`);
        if (config.integrityMode === 'strict') throw new HttpError(503, 'integrity_unavailable');
      }
    }
    if (config.integrityMode === 'strict' && !verified) throw new HttpError(403, 'integrity_required');
    const { created, device } = await store.registerDevice(id, key.der, ipHash(ip), verified);
    return [created ? 201 : 200, { deviceId: id, integrity: device.integrity === 1, serverTime: now() }];
  }

  async function report(req, url, ip) {
    limit(`rep-ip:${ip}`, config.limits.reportIpHour);
    const raw = await readBody(req);
    const { device } = await authenticate(req, url, raw);
    const body = parseJson(raw);
    limit(`rep-h:${device.id}`, config.limits.reportDeviceHour);
    limit(`rep-d:${device.id}`, config.limits.reportDeviceDay);
    const [cLat, cLon] = readCoords(body, 'lat', 'lon');
    const [rLat, rLon] = readCoords(body, 'reporterLat', 'reporterLon');
    if (body.type !== 'MOBILE' && body.type !== 'FIXED') throw new HttpError(400, 'bad_type');
    if (!optInt(body.direction, 0, 359)) throw new HttpError(400, 'bad_direction');
    if (!optInt(body.speedLimit, 10, 200)) throw new HttpError(400, 'bad_speed_limit');
    if (!optInt(body.heading, 0, 359)) throw new HttpError(400, 'bad_heading');
    if (distanceM(cLat, cLon, rLat, rLon) > config.reportMaxDistanceM) throw new HttpError(422, 'too_far');
    await store.touch(device.id);
    if (store.isBanned(device)) {
      // Shadow ban: look successful, change nothing.
      return [201, { status: 'created', camera: { id: randomBytes(12).toString('base64url'), verified: false } }];
    }
    const result = await store.report(device, {
      lat: cLat, lon: cLon, type: body.type, direction: body.direction ?? null, speedLimit: body.speedLimit ?? null, heading: body.heading ?? null,
    });
    if (result.status === 'area_limit') throw new HttpError(429, 'area_limit', { retryAfter: 600 });
    return [result.status === 'created' ? 201 : 200, { status: result.status, camera: publicCamera(result.camera) }];
  }

  async function dispute(req, url, ip) {
    limit(`rep-ip:${ip}`, config.limits.reportIpHour);
    const raw = await readBody(req);
    const { device } = await authenticate(req, url, raw);
    const body = parseJson(raw);
    limit(`rep-h:${device.id}`, config.limits.reportDeviceHour);
    limit(`rep-d:${device.id}`, config.limits.reportDeviceDay);
    if (!Number.isSafeInteger(body.osmId) || body.osmId <= 0) throw new HttpError(400, 'bad_osm_id');
    const [cLat, cLon] = readCoords(body, 'lat', 'lon');
    const [rLat, rLon] = readCoords(body, 'reporterLat', 'reporterLon');
    if (distanceM(cLat, cLon, rLat, rLon) > config.reportMaxDistanceM) throw new HttpError(422, 'too_far');
    await store.touch(device.id);
    if (store.isBanned(device)) return [200, { status: 'joined', camera: { id: randomBytes(12).toString('base64url'), osmId: body.osmId } }];
    const result = await store.dispute(device, { osmId: body.osmId, lat: cLat, lon: cLon });
    return [result.status === 'created' ? 201 : 200, { status: result.status, camera: publicCamera(result.camera) }];
  }

  async function vote(req, url, ip, cameraId) {
    limit(`vote-ip:${ip}`, config.limits.voteIpHour);
    const raw = await readBody(req);
    const { device } = await authenticate(req, url, raw);
    const body = parseJson(raw);
    limit(`vote-h:${device.id}`, config.limits.voteDeviceHour);
    if (typeof body.present !== 'boolean') throw new HttpError(400, 'bad_vote');
    const [rLat, rLon] = readCoords(body, 'reporterLat', 'reporterLon');
    await store.touch(device.id);
    const camera = await store.camera(cameraId);
    if (!camera || camera.deleted) throw new HttpError(404, 'not_found');
    if (distanceM(camera.lat, camera.lon, rLat, rLon) > config.voteMaxDistanceM) throw new HttpError(422, 'too_far');
    if (store.isBanned(device)) return [200, { status: 'ok', camera: publicCamera(camera) }];
    const result = await store.vote(device, cameraId, body.present);
    if (result.status === 'gone') throw new HttpError(404, 'not_found');
    return [200, { status: result.status, camera: publicCamera(result.camera) }];
  }

  async function pending(req, url) {
    const { device } = await authenticate(req, url, Buffer.alloc(0));
    limit(`pend-h:${device.id}`, config.limits.pendingDeviceHour);
    const pLat = Number(url.searchParams.get('lat'));
    const pLon = Number(url.searchParams.get('lon'));
    if (!lat(pLat) || !lon(pLon)) throw new HttpError(400, 'bad_coordinates');
    await store.touch(device.id);
    return [200, { cameras: (await store.pending(pLat, pLon)).map(publicCamera), serverTime: now() }];
  }

  async function sync(url, ip) {
    limit(`sync:${ip}`, config.limits.syncIpMin);
    const since = Number(url.searchParams.get('since') ?? 0);
    if (!Number.isSafeInteger(since) || since < 0) throw new HttpError(400, 'bad_since');
    const box = {};
    for (const [k, check, d] of [['south', lat, -90], ['north', lat, 90], ['west', lon, -180], ['east', lon, 180]]) {
      const raw = url.searchParams.get(k);
      box[k] = raw === null ? d : Number(raw);
      if (!check(box[k])) throw new HttpError(400, 'bad_bbox');
    }
    if (box.south > box.north || box.west > box.east) throw new HttpError(400, 'bad_bbox');
    const result = await store.changes(since, box);
    return [200, { cameras: result.cameras.map(publicCamera), cursor: result.cursor, more: result.more, serverTime: now() }];
  }

  /** Public, unsigned: estimated road surface temperature around a point (no data is stored). */
  async function roadTemperature(url, ip) {
    limit(`rt:${ip}`, config.limits.roadTempIpMin);
    const pLat = Number(url.searchParams.get('lat'));
    const pLon = Number(url.searchParams.get('lon'));
    if (url.searchParams.get('lat') === null || url.searchParams.get('lon') === null || !lat(pLat) || !lon(pLon)) {
      throw new HttpError(400, 'bad_coordinates');
    }
    const value = await roadTemp.get(pLat, pLon);
    if (!value) throw new HttpError(503, 'no_data', { retryAfter: 300 });
    return [200, value];
  }

  /** TEST MODE traffic: one speed sample in, warnings and "all clear" for this driver out. */
  async function trafficSample(req, url) {
    if (!config.trafficEnabled) throw new HttpError(404, 'not_found');
    const raw = await readBody(req);
    const { device } = await authenticate(req, url, raw);
    const body = parseJson(raw);
    limit(`traffic:${device.id}`, config.limits.trafficDeviceMin);
    const [sLat, sLon] = readCoords(body, 'lat', 'lon');
    if (!isNum(body.speedKmh) || body.speedKmh < 0 || body.speedKmh > 300) throw new HttpError(400, 'bad_speed');
    if (!optInt(body.heading, 0, 359)) throw new HttpError(400, 'bad_heading');
    if (!optInt(body.limitKmh, 5, 200)) throw new HttpError(400, 'bad_speed_limit');
    await store.touch(device.id);
    const sample = { lat: sLat, lon: sLon, speedKmh: body.speedKmh, heading: body.heading ?? null, limitKmh: body.limitKmh ?? null };
    // Banned devices still get warnings, but their samples are not counted.
    const result = traffic.ingest(device.id, sample, { record: !store.isBanned(device) });
    return [200, { ...result, heatmap: traffic.isMaster(device.id), serverTime: now() }];
  }

  /** The full heatmap, only for devices in TRAFFIC_MASTER_DEVICES. */
  async function trafficHeatmap(req, url) {
    if (!config.trafficEnabled) throw new HttpError(404, 'not_found');
    const { device } = await authenticate(req, url, Buffer.alloc(0));
    if (!traffic.isMaster(device.id)) throw new HttpError(403, 'forbidden');
    limit(`heatmap:${device.id}`, config.limits.heatmapDeviceMin);
    const box = {};
    for (const [k, check] of [['south', lat], ['north', lat], ['west', lon], ['east', lon]]) {
      box[k] = Number(url.searchParams.get(k));
      if (url.searchParams.get(k) === null || !check(box[k])) throw new HttpError(400, 'bad_bbox');
    }
    if (box.south > box.north || box.west > box.east || box.north - box.south > 5 || box.east - box.west > 8) throw new HttpError(400, 'bad_bbox');
    return [200, { cells: traffic.heatmap(box), serverTime: now() }];
  }

  async function route(req, url, ip) {
    const path = url.pathname;
    if (req.method === 'GET' && path === '/health') return [200, { ok: true }];
    if (req.method === 'GET' && path === '/v1/cameras') return sync(url, ip);
    if (req.method === 'GET' && path === '/v1/cameras/pending') return pending(req, url);
    if (req.method === 'GET' && path === '/v1/road-temperature') return roadTemperature(url, ip);
    if (req.method === 'GET' && path === '/v1/traffic/heatmap') return trafficHeatmap(req, url);
    if (req.method === 'POST') {
      const type = String(req.headers['content-type'] || '').split(';')[0].trim();
      if (type !== 'application/json') throw new HttpError(415, 'json_only');
      if (path === '/v1/devices') return register(req, url, ip);
      if (path === '/v1/cameras') return report(req, url, ip);
      if (path === '/v1/disputes') return dispute(req, url, ip);
      if (path === '/v1/traffic/samples') return trafficSample(req, url);
      const m = /^\/v1\/cameras\/([A-Za-z0-9_-]{8,32})\/votes$/.exec(path);
      if (m) return vote(req, url, ip, m[1]);
    }
    throw new HttpError(404, 'not_found');
  }

  async function handle(req, res) {
    let status = 500;
    let payload = { error: 'internal' };
    const headers = {
      'content-type': 'application/json; charset=utf-8',
      'x-content-type-options': 'nosniff',
      'cache-control': 'no-store',
    };
    try {
      const ip = clientIp(req);
      limit(`ip:${ip}`, config.limits.ipAll);
      if ((req.url || '').length > 512) throw new HttpError(414, 'uri_too_long');
      const url = new URL(req.url, 'http://localhost');
      [status, payload] = await route(req, url, ip);
      if (req.method === 'GET' && url.pathname === '/v1/cameras') headers['cache-control'] = 'public, max-age=15';
    } catch (e) {
      if (e instanceof HttpError) {
        status = e.status;
        payload = { error: e.code, ...e.extra };
        if (e.extra.retryAfter) headers['retry-after'] = String(e.extra.retryAfter);
      } else {
        log.error?.(e);
      }
    }
    const text = JSON.stringify(payload);
    headers['content-length'] = Buffer.byteLength(text);
    // An oversized body was not read to the end, so the connection cannot be reused.
    if (status === 413) headers.connection = 'close';
    res.writeHead(status, headers);
    res.end(text);
  }

  return { handle, store, limiter, roadTemp, traffic };
}
