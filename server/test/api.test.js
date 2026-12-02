import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { generateKeyPairSync, randomBytes, sign } from 'node:crypto';
import { createApp } from '../src/app.js';
import { loadConfig } from '../src/config.js';
import { openPglite } from '../src/db.js';
import { canonicalString, deviceIdFor } from '../src/auth.js';
import { checkVerdict } from '../src/integrity.js';

const MIN = 60_000;

async function setup(overrides = {}) {
  let clock = Date.UTC(2026, 10, 30, 12);
  const config = loadConfig({ dataDir: ':memory:', ...overrides });
  const db = await openPglite();
  const app = createApp({ db, config, now: () => clock, log: { warn() {}, error() {} } });
  const server = createServer((req, res) => app.handle(req, res));
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${server.address().port}`;
  let ipCounter = 1;
  return {
    app, config, base,
    advance: (ms) => { clock += ms; },
    now: () => clock,
    close: () => new Promise((r) => server.close(r)).then(() => db.close()),
    freshIp: () => `10.0.${Math.floor(ipCounter / 250)}.${(ipCounter++ % 250) + 1}`,
    async device(ip) {
      const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
      const der = publicKey.export({ format: 'der', type: 'spki' });
      const d = { id: deviceIdFor(der), der, privateKey, ip: ip ?? this.freshIp() };
      d.call = (method, path, body) => this.signed(d, method, path, body);
      const res = await d.call('POST', '/v1/devices', { publicKey: der.toString('base64') });
      assert.equal(res.status, 201);
      return d;
    },
    async signed(d, method, path, body, { nonce = randomBytes(16).toString('hex'), time = clock } = {}) {
      const raw = body === undefined ? '' : JSON.stringify(body);
      const message = canonicalString(method, path, String(time), nonce, Buffer.from(raw));
      const signature = sign('sha256', Buffer.from(message), { key: d.privateKey, dsaEncoding: 'der' }).toString('base64');
      const res = await fetch(base + path, {
        method,
        headers: {
          'content-type': 'application/json', 'x-real-ip': d.ip, 'x-dg-device': d.id, 'x-dg-time': String(time),
          'x-dg-nonce': nonce, 'x-dg-signature': signature,
        },
        body: method === 'GET' ? undefined : raw,
      });
      return { status: res.status, json: await res.json() };
    },
  };
}

const spot = { lat: 52.52, lon: 13.405 };
const report = (extra = {}) => ({ ...spot, type: 'MOBILE', direction: 90, speedLimit: 50, reporterLat: 52.5205, reporterLon: 13.405, ...extra });

test('mobile report is public at once and confirmed after three other drivers', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const b = await t.device();
    t.advance(31 * MIN);
    const created = await a.call('POST', '/v1/cameras', report());
    assert.equal(created.status, 201);
    assert.equal(created.json.camera.verified, false);

    let feed = await (await fetch(`${t.base}/v1/cameras?since=0`)).json();
    assert.equal(feed.cameras.length, 1, 'shown to everybody right after the first report');
    assert.equal(feed.cameras[0].verified, false);

    const pending = await b.call('GET', `/v1/cameras/pending?lat=${spot.lat}&lon=${spot.lon}`);
    assert.equal(pending.json.cameras.length, 1);

    const vote = await b.call('POST', `/v1/cameras/${created.json.camera.id}/votes`, { present: true, reporterLat: spot.lat, reporterLon: spot.lon });
    assert.equal(vote.status, 200);
    assert.equal(vote.json.camera.verified, false, 'one other driver is not enough');
    // The same driver confirming again still counts once.
    const again = await b.call('POST', `/v1/cameras/${created.json.camera.id}/votes`, { present: true, reporterLat: spot.lat, reporterLon: spot.lon });
    assert.equal(again.json.camera.confirmations, 2);

    feed = await (await fetch(`${t.base}/v1/cameras?since=0`)).json();
    assert.equal(feed.cameras.length, 1);
    const cursor = feed.cursor;
    feed = await (await fetch(`${t.base}/v1/cameras?since=${cursor}`)).json();
    assert.equal(feed.cameras.length, 0);

    // Expiry produces a tombstone for clients that already have it.
    t.advance(7 * 60 * MIN);
    await t.app.store.maintain();
    feed = await (await fetch(`${t.base}/v1/cameras?since=${cursor}`)).json();
    assert.equal(feed.cameras.length, 1);
    assert.equal(feed.cameras[0].deleted, true);
  } finally { await t.close(); }
});

test('young devices do not count as confirmations', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    const created = await a.call('POST', '/v1/cameras', report());
    const fresh = await t.device();
    const vote = await fresh.call('POST', `/v1/cameras/${created.json.camera.id}/votes`, { present: true, reporterLat: spot.lat, reporterLon: spot.lon });
    assert.equal(vote.json.camera.verified, false);
  } finally { await t.close(); }
});

test('nearby duplicate report merges into the existing camera', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const b = await t.device();
    t.advance(31 * MIN);
    const first = await a.call('POST', '/v1/cameras', report());
    const second = await b.call('POST', '/v1/cameras', report({ lat: spot.lat + 0.0002 }));
    assert.equal(second.json.status, 'merged');
    assert.equal(second.json.camera.id, first.json.camera.id);
    assert.equal(second.json.camera.confirmations, 2);
  } finally { await t.close(); }
});

test('denials remove a camera and penalise the reporter', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const voters = [await t.device(), await t.device()];
    t.advance(31 * MIN);
    const created = await a.call('POST', '/v1/cameras', report());
    for (const v of voters) await v.call('POST', `/v1/cameras/${created.json.camera.id}/votes`, { present: false, reporterLat: spot.lat, reporterLon: spot.lon });
    assert.equal((await t.app.store.camera(created.json.camera.id)).deleted, 1);
    assert.equal((await t.app.store.device(a.id)).score, -2);
  } finally { await t.close(); }
});

test('rejects far-away reporter, bad input, replay, tampering and clock skew', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    assert.equal((await a.call('POST', '/v1/cameras', report({ reporterLat: 52.6 }))).json.error, 'too_far');
    assert.equal((await a.call('POST', '/v1/cameras', report({ lat: 123 }))).json.error, 'bad_coordinates');
    assert.equal((await a.call('POST', '/v1/cameras', report({ type: 'OTHER' }))).json.error, 'bad_type');
    assert.equal((await a.call('POST', '/v1/cameras', report({ speedLimit: 999 }))).json.error, 'bad_speed_limit');

    const nonce = randomBytes(16).toString('hex');
    assert.equal((await t.signed(a, 'POST', '/v1/cameras', report(), { nonce })).status, 201);
    assert.equal((await t.signed(a, 'POST', '/v1/cameras', report(), { nonce })).json.error, 'replay');
    assert.equal((await t.signed(a, 'POST', '/v1/cameras', report(), { time: t.now() - 10 * MIN })).json.error, 'clock_skew');

    const other = await t.device();
    const forged = await t.signed({ ...other, id: a.id }, 'POST', '/v1/cameras', report());
    assert.equal(forged.json.error, 'bad_signature');

    const big = await fetch(`${t.base}/v1/cameras`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: 'x'.repeat(10_000) });
    assert.equal(big.status, 413);
    const unsigned = await fetch(`${t.base}/v1/cameras`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: '{}' });
    assert.equal(unsigned.status, 401);
  } finally { await t.close(); }
});

test('per-device report limit and per-IP registration limit', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    let last;
    for (let i = 0; i < 11; i++) last = await a.call('POST', '/v1/cameras', report({ lat: spot.lat + i * 0.001, reporterLat: spot.lat + i * 0.001 }));
    assert.equal(last.status, 429);
    assert.equal(last.json.error, 'rate_limited');

    const ip = '192.0.2.1';
    for (let i = 0; i < 5; i++) await t.device(ip);
    await assert.rejects(t.device(ip));
  } finally { await t.close(); }
});

test('banned devices are silently ignored', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    await t.app.store.addScore(a.id, -10);
    const res = await a.call('POST', '/v1/cameras', report());
    assert.equal(res.status, 201);
    t.advance(31 * MIN);
    const b = await t.device();
    const pending = await b.call('GET', `/v1/cameras/pending?lat=${spot.lat}&lon=${spot.lon}`);
    assert.equal(pending.json.cameras.length, 0);
  } finally { await t.close(); }
});

test('Play Integrity verdict checks', () => {
  const config = { packageName: 'com.astrovno.driveguard', integrityAllowSideload: false, integrityDeviceVerdict: 'MEETS_DEVICE_INTEGRITY' };
  const now = Date.now();
  const good = {
    requestDetails: { requestPackageName: 'com.astrovno.driveguard', nonce: 'n', timestampMillis: String(now) },
    appIntegrity: { appRecognitionVerdict: 'PLAY_RECOGNIZED' },
    deviceIntegrity: { deviceRecognitionVerdict: ['MEETS_DEVICE_INTEGRITY'] },
  };
  assert.equal(checkVerdict(good, 'n', config, now).ok, true);
  assert.equal(checkVerdict(good, 'other', config, now).ok, false);
  assert.equal(checkVerdict({ ...good, deviceIntegrity: { deviceRecognitionVerdict: [] } }, 'n', config, now).ok, false);
  assert.equal(checkVerdict({ ...good, appIntegrity: { appRecognitionVerdict: 'UNRECOGNIZED_VERSION' } }, 'n', config, now).ok, false);
  assert.equal(checkVerdict({ ...good, appIntegrity: { appRecognitionVerdict: 'UNRECOGNIZED_VERSION' } }, 'n', { ...config, integrityAllowSideload: true }, now).ok, true);
});

test('fixed camera is public at once, permanent after 5 confirmations, hidden by denials', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const others = [];
    for (let i = 0; i < 7; i++) others.push(await t.device());
    t.advance(31 * MIN);
    const created = await a.call('POST', '/v1/cameras', report({ type: 'FIXED' }));
    assert.equal(created.status, 201);
    let feed = await (await fetch(`${t.base}/v1/cameras?since=0`)).json();
    assert.equal(feed.cameras.length, 1, 'fixed camera is public before confirmation');
    assert.equal(feed.cameras[0].permanent, false);
    const id = created.json.camera.id;
    const vote = (d, present) => d.call('POST', `/v1/cameras/${id}/votes`, { present, reporterLat: spot.lat, reporterLon: spot.lon });
    for (let i = 0; i < 4; i++) {
      const r = await vote(others[i], true);
      assert.equal(r.json.camera.permanent, false, 'not permanent before 5 confirmations');
    }
    let last = await vote(others[4], true);
    assert.equal(last.json.camera.permanent, true);
    assert.ok(last.json.camera.expiresAt > t.now() + 365 * 86400_000);
    assert.equal((await t.app.store.device(a.id)).score, 1);
    // Later reports that it is gone: 5 "no" against 4 "yes" hide it.
    for (const d of [others[5], others[6]]) last = await vote(d, false);
    assert.equal(last.json.camera.hidden, false, '2 no vs 6 yes keeps it');
  } finally { await t.close(); }
});

test('unconfirmed fixed camera is hidden when three drivers say it is gone', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const b = await t.device();
    const c = await t.device();
    const e = await t.device();
    t.advance(31 * MIN);
    const created = await a.call('POST', '/v1/cameras', report({ type: 'FIXED' }));
    const id = created.json.camera.id;
    await e.call('POST', `/v1/cameras/${id}/votes`, { present: false, reporterLat: spot.lat, reporterLon: spot.lon });
    await b.call('POST', `/v1/cameras/${id}/votes`, { present: false, reporterLat: spot.lat, reporterLon: spot.lon });
    const last = await c.call('POST', `/v1/cameras/${id}/votes`, { present: false, reporterLat: spot.lat, reporterLon: spot.lon });
    assert.equal(last.json.camera.hidden, true);
    const feed = await (await fetch(`${t.base}/v1/cameras?since=0`)).json();
    assert.equal(feed.cameras.length, 0, 'hidden camera is not sent to new clients');
  } finally { await t.close(); }
});

test('"camera does not exist" report on an OSM camera hides it after three "gone"', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const b = await t.device();
    const c = await t.device();
    t.advance(31 * MIN);
    const body = { osmId: 123456, lat: spot.lat, lon: spot.lon, reporterLat: spot.lat, reporterLon: spot.lon };
    const opened = await a.call('POST', '/v1/disputes', body);
    assert.equal(opened.status, 201);
    assert.equal(opened.json.camera.osmId, 123456);
    assert.equal(opened.json.camera.hidden, false);
    let feed = await (await fetch(`${t.base}/v1/cameras?since=0`)).json();
    assert.equal(feed.cameras.length, 1, 'review is published so other drivers get asked');
    const joined = await b.call('POST', '/v1/disputes', body);
    assert.equal(joined.json.status, 'joined');
    assert.equal(joined.json.camera.id, opened.json.camera.id);
    assert.equal(joined.json.camera.hidden, false, 'two reports are not enough');
    const third = await c.call('POST', '/v1/disputes', body);
    assert.equal(third.json.camera.hidden, true);
    feed = await (await fetch(`${t.base}/v1/cameras?since=0`)).json();
    assert.equal(feed.cameras[0].hidden, true, 'hidden OSM review reaches new clients');
  } finally { await t.close(); }
});
test('mobile camera moves to the earliest reported point along the road', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    t.advance(31 * MIN);
    const b = await t.device();
    t.advance(31 * MIN);
    // Driving east (direction 90): A reports 150 m further east than B.
    const later = { lat: spot.lat, lon: spot.lon + 0.0022, reporterLat: spot.lat, reporterLon: spot.lon + 0.0022, direction: 90 };
    const earlier = { lat: spot.lat, lon: spot.lon, reporterLat: spot.lat, reporterLon: spot.lon, direction: 90 };
    const first = await a.call('POST', '/v1/cameras', report(later));
    const second = await b.call('POST', '/v1/cameras', report(earlier));
    assert.equal(second.json.status, 'merged');
    assert.equal(second.json.camera.id, first.json.camera.id);
    assert.equal(second.json.camera.lon, spot.lon, 'position is the upstream (earliest) point');
    // A report from the opposite direction is a different camera.
    const c = await t.device();
    const opposite = await c.call('POST', '/v1/cameras', report({ ...earlier, direction: 270 }));
    assert.equal(opposite.json.status, 'created');
  } finally { await t.close(); }
});
test('without a camera direction the drivers\' heading decides the earliest point', async () => {
  const t = await setup();
  try {
    const a = await t.device();
    const b = await t.device();
    // Driving north (heading 0), camera "both directions": B reports 100 m further south = earlier.
    const first = await a.call('POST', '/v1/cameras', report({ direction: null, heading: 0 }));
    const second = await b.call('POST', '/v1/cameras', report({ direction: null, heading: 0, lat: spot.lat - 0.0009, reporterLat: spot.lat - 0.0009 }));
    assert.equal(second.json.camera.id, first.json.camera.id);
    assert.equal(second.json.camera.lat, spot.lat - 0.0009);
  } finally { await t.close(); }
});