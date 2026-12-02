import { createRemoteJWKSet, jwtVerify, type JWTVerifyGetKey } from 'jose';
import type { Config } from './env';

export const APP_CHECK_JWKS_URL = 'https://firebaseappcheck.googleapis.com/v1/jwks';

let remoteJwks: JWTVerifyGetKey | undefined;
const appCheckJwks = (): JWTVerifyGetKey => (remoteJwks ??= createRemoteJWKSet(new URL(APP_CHECK_JWKS_URL)));

/** Verifies a Firebase App Check token. Any failure, including a JWKS fetch error, counts as not verified. */
export async function verifyAppCheck(
  token: string | null,
  firebase: Config['firebase'],
  keys: JWTVerifyGetKey = appCheckJwks(),
): Promise<boolean> {
  if (!token) return false;
  try {
    const { payload } = await jwtVerify(token, keys, {
      algorithms: ['RS256'],
      typ: 'JWT',
      issuer: `https://firebaseappcheck.googleapis.com/${firebase.projectNumber}`,
      audience: `projects/${firebase.projectNumber}`,
    });
    return payload.sub === firebase.appId;
  } catch {
    return false;
  }
}

export type Credential = { kind: 'app_check' } | { kind: 'invite'; label: string };

const hex = (buf: ArrayBuffer): string => Array.from(new Uint8Array(buf), (b) => b.toString(16).padStart(2, '0')).join('');

/** Returns the label whose hash matches the token. Every entry is compared, so timing does not reveal which one matched. */
export async function verifyInvite(token: string | null, invites: Config['invites']): Promise<string | null> {
  if (!token || invites.length === 0) return null;
  const presented = hex(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(token)));
  let match: string | null = null;
  for (const [label, hash] of invites) {
    let diff = 0;
    for (let i = 0; i < presented.length; i++) diff |= presented.charCodeAt(i) ^ hash.charCodeAt(i);
    if (diff === 0) match = label;
  }
  return match;
}
