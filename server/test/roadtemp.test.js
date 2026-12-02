import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { createApp } from '../src/app.js';
import { loadConfig } from '../src/config.js';
import { openPglite } from '../src/db.js';
import { RoadTemperatureService, gridCell, pickHourly } from '../src/roadtemp.js';

const HOUR = 3600_000;
const T0 = Date.UTC(2026, 11, 2, 6); // 06:00 UTC

/** Open-Meteo-shaped hourly response: surface -2 °C at 06:00, 0 °C at 07:00. */
function hourly(start = T0) {
  const time = [0, 1, 2].map((h) => (start + h * HOUR) / 1000);
  return { hourly: { time, soil_temperature_0cm: [-2, 0, 1.5], temperature_2m: [1, 2, 3] } };
}

function fakeFetch(body = hourly(), status = 200) {
  const calls = [];
  const fn = async (url) => { calls.push(url); return { ok: status === 200, status, json: async () => body }; };
  fn.calls = calls;
  return fn;
}

test('grid cell is the centre of a 0.1 degree square', () => {
  assert.deepEqual(gridCell(55.1912, 30.2049), { lat: 55.15, lon: 30.25, key: '55.15,30.25' });
  assert.equal(gridCell(55.11, 30.21).key, gridCell(55.19, 30.29).key);
  assert.notEqual(gridCell(55.09, 30.2).key, gridCell(55.11, 30.2).key);
  assert.equal(gridCell(-33.87, -151.21).key, '-33.85,-151.25');
});

test('hourly values are interpolated to the current time', () => {
  assert.deepEqual(pickHourly(hourly(), T0 + HOUR / 2), { surfaceC: -1, airC: 1.5 });
  assert.deepEqual(pickHourly(hourly(), T0), { surfaceC: -2, airC: 1 });
  assert.equal(pickHourly(hourly(), T0 - HOUR), null);
  assert.equal(pickHourly({ hourly: { time: [1, 2], soil_temperature_0cm: [null, 1] } }, 1500), null);
  assert.equal(pickHourly({}, T0), null);
});

test('one upstream call per cell until the cache expires', async () => {
  let clock = T0 + 10 * 60_000;
  const fetchFn = fakeFetch();
  const service = new RoadTemperatureService({ config: loadConfig({ dataDir: ':memory:' }), now: () => clock, fetchFn, log: {} });
  const [a, b] = await Promise.all([service.get(55.19, 30.2), service.get(55.12, 30.28)]);
  assert.equal(fetchFn.calls.length, 1);
  assert.match(fetchFn.calls[0], /latitude=55\.15&longitude=30\.25&hourly=soil_temperature_0cm/);
  assert.equal(a.surfaceC, b.surfaceC);
  assert.equal(a.estimate, true);
  clock += 14 * 60_000;
  await service.get(55.19, 30.2);
  assert.equal(fetchFn.calls.length, 1);
  clock += 2 * 60_000;
  await service.get(55.19, 30.2);
  assert.equal(fetchFn.calls.length, 2);
});

test('falls back to a stale value when the provider fails, then gives up', async () => {
  let clock = T0 + 10 * 60_000;
  let failing = false;
  const fetchFn = async () => (failing ? { ok: false, status: 500, json: async () => ({}) } : { ok: true, status: 200, json: async () => hourly(clock - (clock % HOUR)) });
  const service = new RoadTemperatureService({ config: loadConfig({ dataDir: ':memory:' }), now: () => clock, fetchFn, log: {} });
  assert.ok(await service.get(55.19, 30.2));
  failing = true;
  clock += 30 * 60_000;
  assert.ok(await service.get(55.19, 30.2), 'stale value within 90 min');
  clock += 70 * 60_000;
  assert.equal(await service.get(55.19, 30.2), null);
});

test('upstream budget per hour is respected', async () => {
  const fetchFn = fakeFetch();
  const service = new RoadTemperatureService({
    config: loadConfig({ dataDir: ':memory:', roadTempUpstreamPerHour: 2 }), now: () => T0 + 60_000, fetchFn, log: {},
  });
  assert.ok(await service.get(50.05, 10.05));
  assert.ok(await service.get(51.05, 10.05));
  assert.equal(await service.get(52.05, 10.05), null);
  assert.equal(fetchFn.calls.length, 2);
});

test('GET /v1/road-temperature', async () => {
  const fetchFn = fakeFetch();
  const db = await openPglite();
  const app = createApp({ db, config: loadConfig({ dataDir: ':memory:' }), now: () => T0 + HOUR / 2, fetchFn, log: { warn() {}, error() {} } });
  const server = createServer((req, res) => app.handle(req, res));
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    let res = await fetch(`${base}/v1/road-temperature?lat=55.19&lon=30.2`);
    assert.equal(res.status, 200);
    const body = await res.json();
    assert.equal(body.surfaceC, -1);
    assert.equal(body.airC, 1.5);
    assert.match(body.attribution, /Open-Meteo/);
    res = await fetch(`${base}/v1/road-temperature?lat=95&lon=30`);
    assert.equal(res.status, 400);
    res = await fetch(`${base}/v1/road-temperature?lon=30`);
    assert.equal(res.status, 400);
  } finally {
    await new Promise((r) => server.close(r));
    await db.close();
  }
});
