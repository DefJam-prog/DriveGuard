import { readFileSync } from 'node:fs';
import { sign } from 'node:crypto';

/**
 * Google Play Integrity verification (classic request with a nonce).
 * The token is decrypted by Google's decodeIntegrityToken endpoint using a service account
 * of the Google Cloud project that is linked to the app in Play Console.
 */
export class IntegrityVerifier {
  constructor(config, fetchImpl = globalThis.fetch) {
    this.config = config;
    this.fetch = fetchImpl;
    this.accessToken = null;
    this.accessTokenExpires = 0;
    this.credentials = null;
  }

  get enabled() { return this.config.integrityMode !== 'off'; }

  loadCredentials() {
    if (!this.credentials) {
      if (!this.config.googleCredentials) throw new Error('GOOGLE_APPLICATION_CREDENTIALS is not set');
      this.credentials = JSON.parse(readFileSync(this.config.googleCredentials, 'utf8'));
    }
    return this.credentials;
  }

  async token() {
    if (this.accessToken && Date.now() < this.accessTokenExpires - 60_000) return this.accessToken;
    const sa = this.loadCredentials();
    const now = Math.floor(Date.now() / 1000);
    const enc = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
    const unsigned = `${enc({ alg: 'RS256', typ: 'JWT' })}.${enc({
      iss: sa.client_email, scope: 'https://www.googleapis.com/auth/playintegrity',
      aud: sa.token_uri || 'https://oauth2.googleapis.com/token', iat: now, exp: now + 3600,
    })}`;
    const jwt = `${unsigned}.${sign('RSA-SHA256', Buffer.from(unsigned), sa.private_key).toString('base64url')}`;
    const res = await this.fetch(sa.token_uri || 'https://oauth2.googleapis.com/token', {
      method: 'POST',
      headers: { 'content-type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({ grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer', assertion: jwt }),
      signal: AbortSignal.timeout(10_000),
    });
    if (!res.ok) throw new Error(`Google OAuth HTTP ${res.status}`);
    const json = await res.json();
    this.accessToken = json.access_token;
    this.accessTokenExpires = Date.now() + (json.expires_in || 3600) * 1000;
    return this.accessToken;
  }

  /** Returns { ok, reason }. Never throws for a bad token; throws only on configuration/network errors. */
  async verify(integrityToken, expectedNonce) {
    if (typeof integrityToken !== 'string' || integrityToken.length < 20 || integrityToken.length > 8000) {
      return { ok: false, reason: 'no token' };
    }
    const access = await this.token();
    const res = await this.fetch(
      `https://playintegrity.googleapis.com/v1/${encodeURIComponent(this.config.packageName)}:decodeIntegrityToken`, {
        method: 'POST',
        headers: { authorization: `Bearer ${access}`, 'content-type': 'application/json' },
        body: JSON.stringify({ integrity_token: integrityToken }),
        signal: AbortSignal.timeout(10_000),
      });
    if (res.status === 400) return { ok: false, reason: 'token rejected by Google' };
    if (!res.ok) throw new Error(`Play Integrity HTTP ${res.status}`);
    return checkVerdict((await res.json()).tokenPayloadExternal, expectedNonce, this.config);
  }
}

export function checkVerdict(payload, expectedNonce, config, now = Date.now()) {
  const request = payload?.requestDetails ?? {};
  if (request.requestPackageName !== config.packageName) return { ok: false, reason: 'package' };
  if (request.nonce !== expectedNonce) return { ok: false, reason: 'nonce' };
  const ts = Number(request.timestampMillis);
  if (!Number.isFinite(ts) || Math.abs(now - ts) > 10 * 60_000) return { ok: false, reason: 'stale' };
  const app = payload?.appIntegrity?.appRecognitionVerdict;
  if (app !== 'PLAY_RECOGNIZED' && !(config.integrityAllowSideload && app === 'UNRECOGNIZED_VERSION')) {
    return { ok: false, reason: `app ${app}` };
  }
  const device = payload?.deviceIntegrity?.deviceRecognitionVerdict ?? [];
  const accepted = config.integrityDeviceVerdict === 'MEETS_BASIC_INTEGRITY'
    ? ['MEETS_BASIC_INTEGRITY', 'MEETS_DEVICE_INTEGRITY', 'MEETS_STRONG_INTEGRITY']
    : ['MEETS_DEVICE_INTEGRITY', 'MEETS_STRONG_INTEGRITY'];
  if (!device.some((v) => accepted.includes(v))) return { ok: false, reason: 'device' };
  return { ok: true };
}
