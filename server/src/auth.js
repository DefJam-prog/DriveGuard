import { createHash, createPublicKey, verify } from 'node:crypto';

/** Device id = first 32 hex characters of sha256(SubjectPublicKeyInfo DER). */
export function deviceIdFor(spkiDer) {
  return createHash('sha256').update(spkiDer).digest('hex').slice(0, 32);
}

/** The nonce the app passes to Play Integrity: base64url(sha256(public key)). */
export function integrityNonceFor(spkiDer) {
  return createHash('sha256').update(spkiDer).digest('base64url');
}

/** Parses and validates an EC P-256 public key; throws on anything else. */
export function parsePublicKey(base64) {
  if (typeof base64 !== 'string' || base64.length < 80 || base64.length > 400) throw new Error('bad public key');
  const der = Buffer.from(base64, 'base64');
  const key = createPublicKey({ key: der, format: 'der', type: 'spki' });
  if (key.asymmetricKeyType !== 'ec' || key.asymmetricKeyDetails?.namedCurve !== 'prime256v1') {
    throw new Error('public key must be EC P-256');
  }
  return { der: key.export({ format: 'der', type: 'spki' }), key };
}

export const sha256Hex = (buffer) => createHash('sha256').update(buffer).digest('hex');

/**
 * The string the app signs (SHA256withECDSA, DER signature):
 *   METHOD \n PATH?QUERY \n TIMESTAMP_MS \n NONCE \n sha256hex(body)
 */
export function canonicalString(method, pathWithQuery, timestamp, nonce, body) {
  return `${method.toUpperCase()}\n${pathWithQuery}\n${timestamp}\n${nonce}\n${sha256Hex(body)}`;
}

export function verifySignature(spkiDer, message, signatureBase64) {
  if (typeof signatureBase64 !== 'string' || signatureBase64.length > 200) return false;
  try {
    const key = createPublicKey({ key: spkiDer, format: 'der', type: 'spki' });
    return verify('sha256', Buffer.from(message), { key, dsaEncoding: 'der' }, Buffer.from(signatureBase64, 'base64'));
  } catch {
    return false;
  }
}

export const DEVICE_ID_RE = /^[0-9a-f]{32}$/;
export const NONCE_RE = /^[0-9A-Za-z_-]{16,64}$/;
