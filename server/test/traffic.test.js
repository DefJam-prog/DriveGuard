import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { generateKeyPairSync, randomBytes, sign } from 'node:crypto';
import { createApp } from '../src/app.js';
import { loadConfig } from '../src/config.js';
import { openPglite } from '../src/db.js';
import { canonicalString, deviceIdFor } from '../src/auth.js';
import { TrafficStore, cellOf, sectorOf, slowThresholdKmh } from '../src/traffic.js';

const MIN = 60_000;
// An eastbound road at 52.52 N. 0.001 deg of longitude is about 68 m here.
const ROAD_LAT = 52.52;
const JAM_LON = 13.405;
const at = (dLon) => ({ lat: ROAD_LAT, lon: JAM_LON + dLon });
const east = (dLon, speedKmh, extra = {}) => ({ ...at(dLon), heading: 90, speedKmh, limitKmh: 50, ...extra });
const west = (dLon, speedKmh, extra = {}) => ({ ...at(dLon), heading: 270, speedKmh, limitKmh: 50, ...extra });

function unit(overrides = {}) {
  let clock = Date.UTC(2026, 11, 2, 8);
  const config = loadConfig({ dataDir: ':memory:', ...overrides });
  const store = new TrafficStore(config, () => clock);
  return { store, config, advance: (ms) => { clock += ms; } };
}

test('slow threshold follows the posted limit, with an explicit fallback', () => {
  const c = loadConfig({ dataDir: ':memory:' });
  assert.equal(slowThresholdKmh(30, c), 12);
  assert.equal(slowThresholdKmh(50, c), 20);
  assert.equal(slowThresholdKmh(100, c), 40);
  assert.equal(slowThresholdKmh(130, c), 50);
  assert.equal(slowThresholdKmh(null, c), 20, 'no known limit: fallback');
  assert.equal(slowThresholdKmh(5, c), 10, 'never below the minimum');
});

test('directions are separate segments', () => {
  assert.equal(sectorOf(90), 2);
  assert.equal(sectorOf(270), 6);
  assert.equal(sectorOf(359), 0);
  const a = cellOf(ROAD_LAT, JAM_LON, 150);
  const b = cellOf(ROAD_LAT, JAM_LON + 0.0001, 150);
  assert.deepEqual([a.row, a.col], [b.row, b.col], '7 m apart: same cell');
});

test('one slow device is not a jam; two are, and drivers behind in the same direction are warned', () => {
  const t = unit();
  t.store.ingest('a', east(0, 8));
  assert.deepEqual(t.store.ingest('w', east(-0.01, 60)).warnings, [], 'one device is not enough');
  t.store.ingest('b', east(0.0005, 5));
  const r = t.store.ingest('w', east(-0.01, 60));
  assert.equal(r.warnings.length, 1);
  assert.ok(r.warnings[0].distanceM > 600 && r.warnings[0].distanceM < 750, `distance ${r.warnings[0].distanceM}`);
  assert.equal(r.warnings[0].avgSpeedKmh, 7);
});

test('oncoming traffic and drivers past the jam are not warned', () => {
  const t = unit();
  t.store.ingest('a', east(0, 8));
  t.store.ingest('b', east(0, 5));
  assert.deepEqual(t.store.ingest('o', west(0.01, 60)).warnings, [], 'oncoming (westbound) driver');
  assert.deepEqual(t.store.ingest('p', east(0.01, 60)).warnings, [], 'eastbound driver already past it');
  assert.deepEqual(t.store.ingest('f', east(-0.03, 60)).warnings, [], 'further than 1 km');
});

test('a westbound jam does not warn eastbound drivers', () => {
  const t = unit();
  t.store.ingest('a', west(0, 3));
  t.store.ingest('b', west(0, 4));
  assert.deepEqual(t.store.ingest('e', east(-0.01, 70)).warnings, []);
  assert.equal(t.store.ingest('w', west(0.01, 70)).warnings.length, 1, 'westbound driver behind it is warned');
});

test('traffic lights count too: stopped cars at any limit are a jam in test mode', () => {
  const t = unit();
  t.store.ingest('a', east(0, 0, { limitKmh: null }));
  t.store.ingest('b', east(0, 0, { limitKmh: null }));
  assert.equal(t.store.ingest('w', east(-0.01, 45, { limitKmh: null })).warnings.length, 1);
});

test('recovery sends all clear to warned drivers and the heatmap fades', () => {
  const t = unit();
  t.store.ingest('a', east(0, 8));
  t.store.ingest('b', east(0, 5));
  const warned = t.store.ingest('w', east(-0.01, 60));
  assert.equal(warned.warnings.length, 1);
  const jamId = warned.warnings[0].id;
  assert.equal(t.store.heatmap({ south: 52, north: 53, west: 13, east: 14 })[0].status, 'jam');

  t.advance(MIN);
  // The two cars drive off at normal speed.
  t.store.ingest('a', east(0, 45));
  t.store.ingest('b', east(0, 48));
  const r = t.store.ingest('w', east(-0.008, 60));
  assert.deepEqual(r.warnings, []);
  assert.deepEqual(r.cleared, [jamId]);
  assert.deepEqual(t.store.ingest('w', east(-0.007, 60)).cleared, [], 'all clear is sent once');
  assert.deepEqual(t.store.ingest('x', east(-0.007, 60)).cleared, [], 'never warned, nothing to clear');

  t.advance(10 * MIN);
  t.store.sweep();
  assert.equal(t.store.heatmap({ south: 52, north: 53, west: 13, east: 14 }).length, 0, 'faded and forgotten');
});

test('a jam nobody reports on any more expires, and warned drivers get all clear', () => {
  const t = unit();
  t.store.ingest('a', east(0, 8));
  t.store.ingest('b', east(0, 5));
  const id = t.store.ingest('w', east(-0.01, 60)).warnings[0].id;
  t.advance(4 * MIN);
  assert.equal(t.store.ingest('w', east(-0.01, 0)).cleared.length, 0, 'still within the TTL');
  t.advance(7 * MIN);
  assert.deepEqual(t.store.ingest('w', east(-0.01, 0)).cleared, [id]);
});

test('heatmap shows faded intensity between clear and removal', () => {
  const t = unit();
  t.store.ingest('a', east(0, 8));
  t.store.ingest('b', east(0, 5));
  const box = { south: 52, north: 53, west: 13, east: 14 };
  const before = t.store.heatmap(box)[0].intensity;
  t.store.ingest('c', east(0, 50));
  t.store.ingest('a', east(0, 50));
  t.store.ingest('b', east(0, 50));
  t.advance(2.5 * MIN);
  const cell = t.store.heatmap(box).find((c) => c.status === 'fading');
  assert.ok(cell, 'fading cell present');
  assert.ok(cell.intensity < before && cell.intensity > 0, `${cell.intensity} < ${before}`);
});

// ---- HTTP API ----

async function setup(overrides = {}) {
  let clock = Date.UTC(2026, 11, 2, 8);
  const config = loadConfig({ dataDir: ':memory:', ...overrides });
  const db = await openPglite();
  const app = createApp({ db, config, now: () => clock, log: { warn() {}, error() {} } });
  const server = createServer((req, res) => app.handle(req, res));
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${server.address().port}`;
  let ip = 1;
  const signed = async (d, method, path, body) => {
    const raw = body === undefined ? '' : JSON.stringify(body);
    const nonce = randomBytes(16).toString('hex');
    const message = canonicalString(method, path, String(clock), nonce, Buffer.from(raw));
    const signature = sign('sha256', Buffer.from(message), { key: d.privateKey, dsaEncoding: 'der' }).toString('base64');
    const res = await fetch(base + path, {
      method,
      headers: { 'content-type': 'application/json', 'x-real-ip': d.ip, 'x-dg-device': d.id, 'x-dg-time': String(clock), 'x-dg-nonce': nonce, 'x-dg-signature': signature },
      body: method === 'GET' ? undefined : raw,
    });
    return { status: res.status, json: await res.json() };
  };
  return {
    base,
    advance: (ms) => { clock += ms; },
    close: () => new Promise((r) => server.close(r)).then(() => db.close()),
    async device(keys = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })) {
      const { publicKey, privateKey } = keys;
      const der = publicKey.export({ format: 'der', type: 'spki' });
      const d = { id: deviceIdFor(der), privateKey, ip: `10.1.0.${ip++}` };
      d.call = (method, path, body) => signed(d, method, path, body);
      assert.equal((await d.call('POST', '/v1/devices', { publicKey: der.toString('base64') })).status, 201);
      return d;
    },
  };
}

const BOX = '/v1/traffic/heatmap?south=52&west=13&north=53&east=14';

test('API: samples return warnings; only the master device gets the heatmap', async () => {
  // The master id is set in the server config (TRAFFIC_MASTER_DEVICES), never in the app.
  const masterKeys = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const masterId = deviceIdFor(masterKeys.publicKey.export({ format: 'der', type: 'spki' }));
  const t = await setup({ trafficMasterDevices: new Set([masterId]) });
  try {
    const master = await t.device(masterKeys);
    const a = await t.device();
    const b = await t.device();
    const w = await t.device();
    let r = await a.call('POST', '/v1/traffic/samples', { lat: ROAD_LAT, lon: JAM_LON, speedKmh: 6, heading: 90, limitKmh: 50 });
    assert.equal(r.status, 200);
    assert.equal(r.json.heatmap, false, 'ordinary device: heatmap not offered');
    await b.call('POST', '/v1/traffic/samples', { lat: ROAD_LAT, lon: JAM_LON, speedKmh: 4, heading: 90, limitKmh: null });
    r = await w.call('POST', '/v1/traffic/samples', { lat: ROAD_LAT, lon: JAM_LON - 0.01, speedKmh: 70, heading: 90 });
    assert.equal(r.json.warnings.length, 1);
    assert.equal(r.json.warnings[0].key, undefined, 'internal keys are not exposed');
    // Oncoming driver east of the jam.
    r = await w.call('POST', '/v1/traffic/samples', { lat: ROAD_LAT, lon: JAM_LON + 0.01, speedKmh: 70, heading: 270 });
    assert.deepEqual(r.json.warnings, []);

    assert.equal((await w.call('GET', BOX)).status, 403, 'ordinary device cannot read the heatmap');
    r = await master.call('POST', '/v1/traffic/samples', { lat: 50, lon: 10, speedKmh: 90, heading: 0 });
    assert.equal(r.json.heatmap, true, 'master device: heatmap offered');
    r = await master.call('GET', BOX);
    assert.equal(r.status, 200);
    const jam = r.json.cells.find((c) => c.status === 'jam');
    assert.ok(jam, 'jam cell in the heatmap');
    assert.equal(jam.slowDevices, 2);
    assert.equal(jam.devices, 2);
    assert.equal((await master.call('GET', '/v1/traffic/heatmap?south=0&west=0&north=60&east=60')).status, 400, 'box too large');
  } finally { await t.close(); }
});

test('API: heatmap is closed to everybody when no master is configured', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    assert.equal((await a.call('GET', BOX)).status, 403);
    assert.equal((await fetch(t.base + BOX)).status, 401, 'unsigned request');
  } finally { await t.close(); }
});

test('API: rejects bad samples', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    assert.equal((await a.call('POST', '/v1/traffic/samples', { lat: 99, lon: 0, speedKmh: 5 })).status, 400);
    assert.equal((await a.call('POST', '/v1/traffic/samples', { lat: 1, lon: 1, speedKmh: -1 })).status, 400);
    assert.equal((await a.call('POST', '/v1/traffic/samples', { lat: 1, lon: 1, speedKmh: 5, heading: 400 })).status, 400);
  } finally { await t.close(); }
});
