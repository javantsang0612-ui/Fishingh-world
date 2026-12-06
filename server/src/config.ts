// Configuration comes from environment variables only. See .env.example for every variable.

import path from 'node:path';
import { serverRoot } from './paths.js';

export interface S3Config {
  endpoint: string | null;
  region: string;
  bucket: string;
  accessKeyId: string;
  secretAccessKey: string;
  forcePathStyle: boolean;
}

export interface Config {
  databaseUrl: string;
  databaseSsl: 'auto' | 'require' | 'disable';
  host: string;
  port: number;
  /** For example "https://fish.example.com". Null in development: the request's own host is accepted. */
  publicOrigin: string | null;
  setupToken: string | null;
  trustProxy: boolean | number | string[];
  sessionIdleDays: number;
  sessionMaxDays: number;
  screenshotStorage: 'db' | 's3';
  s3: S3Config | null;
  logLevel: string;
  /** Folder with the built website. Served when it exists. */
  webDist: string;
}

export class ConfigError extends Error {}

type Env = Record<string, string | undefined>;

function str(env: Env, name: string): string | null {
  const v = env[name];
  if (v === undefined) return null;
  const t = v.trim();
  return t === '' ? null : t;
}

function int(env: Env, name: string, def: number, min: number, max: number): number {
  const v = str(env, name);
  if (v === null) return def;
  if (!/^\d+$/.test(v)) throw new ConfigError(`${name} must be a whole number.`);
  const n = Number(v);
  if (n < min || n > max) throw new ConfigError(`${name} must be between ${min} and ${max}.`);
  return n;
}

function bool(env: Env, name: string, def: boolean): boolean {
  const v = str(env, name);
  if (v === null) return def;
  if (/^(1|true|yes|on)$/i.test(v)) return true;
  if (/^(0|false|no|off)$/i.test(v)) return false;
  throw new ConfigError(`${name} must be true or false.`);
}

function oneOf<T extends string>(env: Env, name: string, def: T, allowed: readonly T[]): T {
  const v = str(env, name);
  if (v === null) return def;
  const lower = v.toLowerCase() as T;
  if (!allowed.includes(lower)) throw new ConfigError(`${name} must be one of: ${allowed.join(', ')}.`);
  return lower;
}

function parseTrustProxy(v: string | null): boolean | number | string[] {
  if (v === null) return false;
  if (/^(true|yes|on)$/i.test(v)) return true;
  if (/^(false|no|off|0)$/i.test(v)) return false;
  if (/^\d+$/.test(v)) return Number(v);
  return v
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
}

export function loadConfig(env: Env = process.env): Config {
  const databaseUrl = str(env, 'DATABASE_URL');
  if (!databaseUrl) throw new ConfigError('DATABASE_URL is not set.');

  let publicOrigin: string | null = null;
  const rawOrigin = str(env, 'PUBLIC_ORIGIN');
  if (rawOrigin) {
    let u: URL;
    try {
      u = new URL(rawOrigin);
    } catch {
      throw new ConfigError('PUBLIC_ORIGIN must be a URL such as https://fish.example.com.');
    }
    if (u.protocol !== 'https:' && u.protocol !== 'http:') {
      throw new ConfigError('PUBLIC_ORIGIN must start with https:// or http://.');
    }
    publicOrigin = u.origin;
  }

  const setupToken = str(env, 'SETUP_TOKEN');
  if (setupToken !== null && setupToken.length < 8) {
    throw new ConfigError('SETUP_TOKEN must have at least 8 characters.');
  }

  const sessionIdleDays = int(env, 'SESSION_IDLE_DAYS', 7, 1, 365);
  const sessionMaxDays = int(env, 'SESSION_MAX_DAYS', 30, 1, 365);
  if (sessionMaxDays < sessionIdleDays) {
    throw new ConfigError('SESSION_MAX_DAYS must not be smaller than SESSION_IDLE_DAYS.');
  }

  const screenshotStorage = oneOf(env, 'SCREENSHOT_STORAGE', 'db', ['db', 's3'] as const);
  let s3: S3Config | null = null;
  const bucket = str(env, 'S3_BUCKET');
  const accessKeyId = str(env, 'S3_ACCESS_KEY_ID');
  const secretAccessKey = str(env, 'S3_SECRET_ACCESS_KEY');
  if (screenshotStorage === 's3' && (!bucket || !accessKeyId || !secretAccessKey)) {
    throw new ConfigError('SCREENSHOT_STORAGE=s3 needs S3_BUCKET, S3_ACCESS_KEY_ID and S3_SECRET_ACCESS_KEY.');
  }
  // Also kept with SCREENSHOT_STORAGE=db, so screenshots stored in S3 earlier stay readable.
  if (bucket && accessKeyId && secretAccessKey) {
    s3 = {
      endpoint: str(env, 'S3_ENDPOINT'),
      region: str(env, 'S3_REGION') ?? 'auto',
      bucket,
      accessKeyId,
      secretAccessKey,
      forcePathStyle: bool(env, 'S3_FORCE_PATH_STYLE', false),
    };
  }

  const webDistRaw = str(env, 'WEB_DIST') ?? '../web/dist';

  return {
    databaseUrl,
    databaseSsl: oneOf(env, 'DATABASE_SSL', 'auto', ['auto', 'require', 'disable'] as const),
    host: str(env, 'HOST') ?? '0.0.0.0',
    port: int(env, 'PORT', 8080, 0, 65535),
    publicOrigin,
    setupToken,
    trustProxy: parseTrustProxy(str(env, 'TRUST_PROXY')),
    sessionIdleDays,
    sessionMaxDays,
    screenshotStorage,
    s3,
    logLevel: oneOf(env, 'LOG_LEVEL', 'info', [
      'fatal',
      'error',
      'warn',
      'info',
      'debug',
      'trace',
      'silent',
    ] as const),
    webDist: path.resolve(serverRoot(), webDistRaw),
  };
}
