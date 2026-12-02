# DriveGuard camera sync server

Anonymous sharing of temporary (mobile) speed cameras between DriveGuard users.
No accounts: each phone has an EC P-256 key in the Android Keystore and signs every write.

Runs on the home server completely apart from Tidoryx:

| | DriveGuard | Tidoryx (untouched) |
|---|---|---|
| Directory | `~/driveguard/server` (own git repo `~/driveguard`) | `~/tidoryx/server` |
| pm2 app | `driveguard-api` | `tidoryx-api` |
| Port | `127.0.0.1:3120` | `127.0.0.1:3110` |
| Database | PostgreSQL 16 in Docker container `driveguard-postgres` (volume `driveguard-pgdata`, 127.0.0.1:55440) | SQLite `~/tidoryx/server/data/tidoryx.sqlite` |
| Domain | `driveguard.tavomiestas.lt` (existing wildcard DNS + certificate) | `tidoryx.tavomiestas.lt` |
| nginx | `/etc/nginx/sites-available/driveguard` | `/etc/nginx/sites-available/tidoryx` |

## API

All bodies are JSON, at most 4 KB. Signed requests carry:

```
X-DG-Device:    first 32 hex chars of sha256(public key SPKI DER)
X-DG-Time:      unix time in ms (±5 min)
X-DG-Nonce:     16–64 chars [0-9A-Za-z_-], single use
X-DG-Signature: base64 DER ECDSA-SHA256 over
                METHOD \n PATH?QUERY \n X-DG-Time \n X-DG-Nonce \n sha256hex(body)
```

| Method | Path | Signed | Purpose |
|---|---|---|---|
| POST | `/v1/devices` | yes (with the key in the body) | `{publicKey, integrityToken?}` registers the device |
| POST | `/v1/cameras` | yes | `{lat, lon, type:"MOBILE", direction?, speedLimit?, reporterLat, reporterLon}` reports a camera |
| POST | `/v1/cameras/{id}/votes` | yes | `{present, reporterLat, reporterLon}` "still there" / "gone" |
| GET | `/v1/cameras/pending?lat=&lon=` | yes | unconfirmed cameras within 5 km, for confirmation |
| GET | `/v1/cameras?since=&south=&west=&north=&east=` | no | change feed of confirmed cameras and deletions; `cursor` is the next `since` |
| POST | `/v1/disputes` | yes | `{osmId, lat, lon, reporterLat, reporterLon}` "this OSM camera does not exist" (opens/joins a review) |
| GET | `/v1/road-temperature?lat=&lon=` | no | estimated road surface temperature (see below) |
| POST | `/v1/traffic/samples` | yes | `{lat, lon, speedKmh, heading?, limitKmh?}` speed sample (test mode); returns `{warnings, cleared, heatmap}` |
| GET | `/v1/traffic/heatmap?south=&west=&north=&east=` | yes, master only | heatmap cells; 403 for every device not in `TRAFFIC_MASTER_DEVICES` |
| GET | `/health` | no | liveness |

### Road surface temperature

`GET /v1/road-temperature?lat=&lon=` returns `{surfaceC, airC, fetchedAt, cell, source, estimate, attribution}`
for the 0.1° grid cell (~11 km) around the point, or 503 `no_data`. The value is Open-Meteo's
`soil_temperature_0cm` (the weather model's ground-surface temperature), **not a road sensor reading**.
Open-Meteo's free API is non-commercial, 10,000 calls/day, data under CC BY 4.0 (credit
"Open-Meteo.com" next to the value). The server caches each cell for 15 min (`ROAD_TEMP_TTL_MS`),
shares one upstream call between concurrent requests, serves values up to 90 min old if Open-Meteo
fails (`ROAD_TEMP_STALE_MS`) and makes at most `ROAD_TEMP_UPSTREAM_HOUR` (300) upstream calls per hour.
Coordinates are not stored. Clients: 10 requests/min per IP (`RL_ROAD_TEMP_IP_MIN`).

## Camera types

- **MOBILE** (temporary): public after `MIN_CONFIRMATIONS` (2); removed by `MIN_DENIALS` (2) "gone" votes; 6 h TTL.
- **FIXED**: public at once ("under review"); permanent (no expiry) after `FIXED_PERMANENT_CONFIRMATIONS` (5)
  confirmations by other devices; hidden for everybody after `HIDE_DENIALS` (3) "gone" votes that outnumber
  "still there"; an unconfirmed one lives `FIXED_PENDING_TTL_MS` (30 days).
- **OSM** (review of an OpenStreetMap camera, by `osm_id`): opened by "camera does not exist"; the report counts as
  the first "gone" (`DISPUTE_COUNTS_AS_DENIAL`). 3 "gone" hide the OSM camera in every app; 3 "still there" by
  others close the review.

## Traffic jams (test mode)

Code: `src/traffic.js`, settings `TRAFFIC_*` in `src/config.js`. Held **in memory only**: samples older than
5 min are dropped, a restart forgets everything, and no track is stored, only grid segments.

- **Sample:** during a trip the app sends position, speed, travel direction (the last reliable GPS heading,
  so a stopped car keeps its direction) and the posted limit if known (OSM `maxspeed`, else the limit of a
  camera on the same road within 300 m) every 15 s. A phone standing still for over 10 min stops sending.
- **Slow:** speed below `limit × 0.4`, clamped to 10–50 km/h (50 → 20, 100 → 40, 130 → 50 km/h). Without a
  known limit: below 20 km/h (`TRAFFIC_FALLBACK_KMH`). Traffic lights and junctions are *not* excluded.
- **Segment:** 150 m grid cell + one of 8 travel directions, so each carriageway is separate.
- **Jam:** at least `TRAFFIC_MIN_DEVICES` (2) different phones slow in the segment within 5 min, and at least
  60 % of the phones there slow. For testing alone set `TRAFFIC_MIN_DEVICES=1`.
- **Warning:** a driver gets the jam when it is ahead within 1 km (the camera alert radius), within 60° of
  straight ahead, and the jam's direction matches the driver's within 45°. Oncoming traffic is never warned.
  A jam the driver has passed is forgotten beyond 2 km.
- **All clear:** when a phone passes the segment at normal speed after the last slow report (or no slow
  report arrives for 10 min), the jam is cleared; every driver who was warned gets its id in `cleared`
  on their next sample. The heatmap cell fades out over 5 min.
- **Master device:** only device ids in `TRAFFIC_MASTER_DEVICES` (comma separated, in `.env`) get
  `heatmap: true` and may call `/v1/traffic/heatmap`; all others get 403. The app shows its id under
  Settings → About → "ID устройства". To register it:
  ```sh
  echo 'TRAFFIC_MASTER_DEVICES=<the 32-character id>' >> ~/driveguard/server/.env
  pm2 restart driveguard-api --update-env
  ```

## Abuse protection

- **Confirmation before public:** a camera appears in the public feed only after `MIN_CONFIRMATIONS` (2)
  distinct trusted devices confirmed it (the reporter is the first). Until then only drivers within
  5 km see it, marked "unconfirmed", so they can confirm or reject it.
- **Removal by votes:** `MIN_DENIALS` (2) "gone" votes that outnumber confirmations remove a camera.
- **Reputation:** a confirmed report gives the reporter +1; a removed one −2 (and −1 to its confirmers).
  Devices below −2 are not counted, at −6 they are silently ignored (shadow ban).
- **Young devices** (< 30 min old) do not count as confirmers, so fresh throw-away keys are useless.
- **Proximity:** the phone must be within 1 km of a camera it reports and 2 km of one it votes on.
- **Merging:** a report within 60 m of an existing camera becomes a confirmation, not a duplicate.
- **Flood guard:** at most 20 new unconfirmed cameras per ~5 km area per hour.
- **Rate limits** (app): 120 req/min per IP; registration 5/h and 20/day per IP; reports 10/h and 40/day
  per device, 30/h per IP; votes 60/h per device; feed 30/min per IP. nginx adds its own per-IP limits,
  connection limits, an 8 KB body cap, short timeouts, and a 15 s cache in front of the public feed.
- **Signatures:** replayed nonces, stale timestamps and forged signatures are rejected.
- **Play Integrity** (optional, `INTEGRITY_MODE`): `off` (default), `prefer` (only verified devices count
  as confirmers) or `strict` (registration requires a valid verdict). See below.
- Raw IPs are never stored; only a salted hash of the registration IP.
- Temporary cameras expire after 6 h (extended by confirmations, at most 24 h after the report).

## Deploy / update

From the project folder on the PC:

```powershell
scp -r server/package.json server/ecosystem.config.cjs server/docker-compose.yml server/README.md server/src server/test server/deploy ubuntu:driveguard/server/
ssh ubuntu "cd ~/driveguard/server && npm install && npm test && npm prune --omit=dev && pm2 restart driveguard-api && cd .. && git add -A && git commit -m update"
```

First start:

```sh
cd ~/driveguard/server
PW=$(openssl rand -hex 24)   # once; stored only in .env (chmod 600, not in git)
printf 'POSTGRES_PASSWORD=%s\nDATABASE_URL=postgres://driveguard:%s@127.0.0.1:55440/driveguard\n' "$PW" "$PW" >> .env
docker compose up -d          # PostgreSQL, restarts automatically with Docker
npm install --omit=dev
pm2 start ecosystem.config.cjs && pm2 save
```

The schema is created on startup. Tests use PGlite (PostgreSQL in WebAssembly), so `npm install && npm test`
needs no running database. Backup: `docker exec driveguard-postgres pg_dump -U driveguard driveguard > backup.sql`.

nginx (needs sudo, done once): see the header of `deploy/nginx-driveguard.conf`.

## Enabling Play Integrity

1. In Play Console, link the app to a Google Cloud project (App integrity → Play Integrity API).
2. In that project create a service account, download its JSON key to
   `~/driveguard/server/data/play-integrity.json` (chmod 600).
3. In `~/driveguard/server/.env`:
   ```
   INTEGRITY_MODE=prefer
   GOOGLE_APPLICATION_CREDENTIALS=/home/eugen/driveguard/server/data/play-integrity.json
   ```
   then `pm2 restart driveguard-api --update-env`.
4. In `app/build.gradle.kts` set `PLAY_INTEGRITY_PROJECT_NUMBER` to the project number and rebuild.
   `INTEGRITY_ALLOW_SIDELOAD=1` (default) accepts APKs not installed from Google Play.
