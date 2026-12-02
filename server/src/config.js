// All tunables in one place. Every value can be overridden by an environment variable
// of the same name (see ecosystem.config.cjs and .env on the server).
import { fileURLToPath } from 'node:url';

const num = (name, fallback) => {
  const raw = process.env[name];
  if (raw === undefined || raw === '') return fallback;
  const value = Number(raw);
  if (!Number.isFinite(value)) throw new Error(`${name} must be a number`);
  return value;
};
const str = (name, fallback) => process.env[name] ?? fallback;

export function loadConfig(overrides = {}) {
  return {
    host: str('HOST', '127.0.0.1'),
    port: num('PORT', 3120),
    dataDir: str('DATA_DIR', fileURLToPath(new URL('../data', import.meta.url))),
    packageName: str('ANDROID_PACKAGE', 'com.astrovno.driveguard'),
    // PostgreSQL in the driveguard-postgres Docker container (see docker-compose.yml / .env).
    databaseUrl: str('DATABASE_URL', ''),

    // Temporary (mobile) cameras.
    cameraTtlMs: num('CAMERA_TTL_MS', 6 * 3600_000),
    cameraMaxLifetimeMs: num('CAMERA_MAX_LIFETIME_MS', 24 * 3600_000),
    // Mobile cameras are shown at once; drivers are asked until this many other trusted devices
    // confirmed it (repeat answers from one device count once).
    minConfirmations: num('MIN_CONFIRMATIONS', 3),
    // "No camera here" votes needed to remove a camera (and they must outnumber confirmations).
    minDenials: num('MIN_DENIALS', 2),

    // Fixed cameras: shown at once, permanent after this many confirmations by other devices.
    fixedPermanentConfirmations: num('FIXED_PERMANENT_CONFIRMATIONS', 5),
    // "Camera does not exist" answers that hide a fixed or OSM camera (and must outnumber "still there").
    hideDenials: num('HIDE_DENIALS', 3),
    // An unconfirmed fixed camera (or an unresolved "camera does not exist" report) lives this long.
    fixedPendingTtlMs: num('FIXED_PENDING_TTL_MS', 30 * 86400_000),
    // Whether a "camera does not exist" report counts as the reporter's first "gone" vote.
    disputeCountsAsDenial: str('DISPUTE_COUNTS_AS_DENIAL', '1') === '1',
    // A device's votes count only after it has existed this long (slows down throw-away devices).
    minDeviceAgeMs: num('MIN_DEVICE_AGE_MS', 30 * 60_000),
    // The reporting phone must be this close to the point it reports / votes on.
    reportMaxDistanceM: num('REPORT_MAX_DISTANCE_M', 1000),
    voteMaxDistanceM: num('VOTE_MAX_DISTANCE_M', 2000),
    // Reports closer than this to an existing camera are merged into it as a confirmation.
    mergeDistanceM: num('MERGE_DISTANCE_M', 60),
    // Mobile reports are merged over a longer stretch of road (drivers press the button at different
    // moments), when their directions agree within MOBILE_MERGE_ANGLE_DEG or a direction is unknown.
    mobileMergeDistanceM: num('MOBILE_MERGE_DISTANCE_M', 300),
    mobileMergeAngleDeg: num('MOBILE_MERGE_ANGLE_DEG', 45),
    pendingRadiusM: num('PENDING_RADIUS_M', 5000),
    // At most this many unconfirmed cameras may be created within ~5 km per hour (flood guard).
    maxUnverifiedPerAreaHour: num('MAX_UNVERIFIED_PER_AREA_HOUR', 20),

    // Reputation: confirmed reports raise the score, removed ones lower it.
    scoreTrusted: num('SCORE_MIN_COUNTED', -2), // votes of devices below this are ignored
    scoreBan: num('SCORE_BAN', -6),             // at or below this the device is silently ignored

    // Request signing.
    clockSkewMs: num('CLOCK_SKEW_MS', 5 * 60_000),
    maxBodyBytes: num('MAX_BODY_BYTES', 4096),

    // Play Integrity: off | prefer | strict.
    //  off    - not checked.
    //  prefer - devices without a valid verdict may use the API, but only verified devices
    //           count towards making a camera public.
    //  strict - registration requires a valid verdict.
    integrityMode: str('INTEGRITY_MODE', 'off'),
    googleCredentials: str('GOOGLE_APPLICATION_CREDENTIALS', ''),
    // Accept builds that were not installed from Google Play (UNRECOGNIZED_VERSION).
    integrityAllowSideload: str('INTEGRITY_ALLOW_SIDELOAD', '1') === '1',
    // MEETS_DEVICE_INTEGRITY by default; set to MEETS_BASIC_INTEGRITY to be more lenient.
    integrityDeviceVerdict: str('INTEGRITY_DEVICE_VERDICT', 'MEETS_DEVICE_INTEGRITY'),

    // Traffic jams (TEST MODE, see src/traffic.js). Everything is kept in memory only.
    trafficEnabled: str('TRAFFIC_ENABLED', '1') === '1',
    // Device ids (32 hex chars, shown in the app under Settings -> About) that may see the heatmap.
    // Comma separated. Kept in .env on the server, never in the app or the repository.
    trafficMasterDevices: new Set(str('TRAFFIC_MASTER_DEVICES', '').split(',').map((s) => s.trim().toLowerCase()).filter(Boolean)),
    trafficCellM: num('TRAFFIC_CELL_M', 150),
    // Samples older than this no longer count.
    trafficWindowMs: num('TRAFFIC_WINDOW_MS', 5 * 60_000),
    // Distinct slow devices needed in one segment (cell + direction) to call it a jam.
    trafficMinDevices: num('TRAFFIC_MIN_DEVICES', 2),
    // ...and at least this share of the devices there must be slow.
    trafficSlowShare: num('TRAFFIC_SLOW_SHARE', 0.6),
    // "Slow" = below limit * ratio, clamped to [min, max]; without a known limit: the fallback.
    //   30 -> 12, 50 -> 20, 70 -> 28, 100 -> 40, 130 -> 50 km/h.
    trafficSlowRatio: num('TRAFFIC_SLOW_RATIO', 0.4),
    trafficSlowMinKmh: num('TRAFFIC_SLOW_MIN_KMH', 10),
    trafficSlowMaxKmh: num('TRAFFIC_SLOW_MAX_KMH', 50),
    trafficFallbackKmh: num('TRAFFIC_FALLBACK_KMH', 20),
    // A jam without any slow report for this long is considered gone.
    trafficJamTtlMs: num('TRAFFIC_JAM_TTL_MS', 10 * 60_000),
    // A cleared jam fades out of the heatmap over this time.
    trafficFadeMs: num('TRAFFIC_FADE_MS', 5 * 60_000),
    // Warnings: same rules as the camera alert (1 km ahead, forgotten beyond 2 km).
    trafficWarnRadiusM: num('TRAFFIC_WARN_RADIUS_M', 1000),
    trafficRearmDistanceM: num('TRAFFIC_REARM_DISTANCE_M', 2000),
    trafficAheadAngleDeg: num('TRAFFIC_AHEAD_ANGLE_DEG', 60),
    trafficDirectionToleranceDeg: num('TRAFFIC_DIRECTION_TOLERANCE_DEG', 45),
    trafficMaxWarnings: num('TRAFFIC_MAX_WARNINGS', 3),
    trafficWarnedTtlMs: num('TRAFFIC_WARNED_TTL_MS', 30 * 60_000),
    // Heatmap cells with fewer devices are hidden (1 = show every reported segment, for testing).
    trafficHeatmapMinDevices: num('TRAFFIC_HEATMAP_MIN_DEVICES', 1),
    trafficHeatmapMaxCells: num('TRAFFIC_HEATMAP_MAX_CELLS', 5000),
    trafficMaxSegments: num('TRAFFIC_MAX_SEGMENTS', 200_000),

    // Rate limits: [count, windowMs].
    limits: {
      ipAll: [num('RL_IP_PER_MIN', 120), 60_000],
      registerIpHour: [num('RL_REGISTER_IP_HOUR', 5), 3600_000],
      registerIpDay: [num('RL_REGISTER_IP_DAY', 20), 86400_000],
      reportDeviceHour: [num('RL_REPORT_DEVICE_HOUR', 10), 3600_000],
      reportDeviceDay: [num('RL_REPORT_DEVICE_DAY', 40), 86400_000],
      reportIpHour: [num('RL_REPORT_IP_HOUR', 30), 3600_000],
      voteDeviceHour: [num('RL_VOTE_DEVICE_HOUR', 60), 3600_000],
      voteIpHour: [num('RL_VOTE_IP_HOUR', 300), 3600_000],
      pendingDeviceHour: [num('RL_PENDING_DEVICE_HOUR', 120), 3600_000],
      syncIpMin: [num('RL_SYNC_IP_MIN', 30), 60_000],
      roadTempIpMin: [num('RL_ROAD_TEMP_IP_MIN', 10), 60_000],
      trafficDeviceMin: [num('RL_TRAFFIC_DEVICE_MIN', 12), 60_000],
      heatmapDeviceMin: [num('RL_HEATMAP_DEVICE_MIN', 20), 60_000],
    },
    syncPageSize: num('SYNC_PAGE_SIZE', 500),

    // Road surface temperature (see src/roadtemp.js). Open-Meteo's free API allows 10,000 calls a day.
    openMeteoUrl: str('OPEN_METEO_URL', 'https://api.open-meteo.com/v1/forecast'),
    roadTempTtlMs: num('ROAD_TEMP_TTL_MS', 15 * 60_000),
    roadTempStaleMs: num('ROAD_TEMP_STALE_MS', 90 * 60_000),
    roadTempUpstreamPerHour: num('ROAD_TEMP_UPSTREAM_HOUR', 300),
    roadTempMaxCells: num('ROAD_TEMP_MAX_CELLS', 20_000),
    ...overrides,
  };
}
