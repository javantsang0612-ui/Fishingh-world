import crypto from 'node:crypto';

/** An error that becomes a JSON answer `{error, ...extra}` with the given status. */
export class HttpError extends Error {
  constructor(
    public readonly status: number,
    message: string,
    public readonly extra: Record<string, unknown> = {},
    public readonly headers: Record<string, string> = {},
  ) {
    super(message);
  }
}

export const TOO_MANY = 'Too many attempts. Try again later.';

export function tooMany(retryAfterMs: number): HttpError {
  const sec = Math.max(1, Math.ceil(retryAfterMs / 1000));
  return new HttpError(429, TOO_MANY, { retryAfterSec: sec }, { 'Retry-After': String(sec) });
}

export function sha256(input: string | Buffer): Buffer {
  return crypto.createHash('sha256').update(input).digest();
}

/** 32 random bytes as 43 url-safe characters. */
export function randomToken(): string {
  return crypto.randomBytes(32).toString('base64url');
}

export function uuid(): string {
  return crypto.randomUUID();
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export function isUuid(v: unknown): v is string {
  return typeof v === 'string' && UUID_RE.test(v);
}

export function timingSafeEqualStr(a: string, b: string): boolean {
  const ha = sha256(a);
  const hb = sha256(b);
  return crypto.timingSafeEqual(ha, hb);
}

/** A non-negative decimal string as the protocol sends it. */
export const DECIMAL_RE = /^\d{1,40}(\.\d{1,18})?$/;

/** NUMERIC text from PostgreSQL without trailing zeros: "100.50" -> "100.5", "7.000" -> "7". */
export function dec(v: unknown): string {
  if (v === null || v === undefined) return '0';
  let s = String(v);
  if (s.includes('.')) {
    s = s.replace(/0+$/, '');
    if (s.endsWith('.')) s = s.slice(0, -1);
  }
  if (s === '' || s === '-0') return '0';
  return s;
}

export function decOrNull(v: unknown): string | null {
  return v === null || v === undefined ? null : dec(v);
}

export function num(v: unknown): number {
  if (v === null || v === undefined) return 0;
  return Number(v);
}

export function numOrNull(v: unknown): number | null {
  return v === null || v === undefined ? null : Number(v);
}

/** True for line breaks and control characters (C0, DEL, C1, line and paragraph separators). */
export function hasControlChars(s: string): boolean {
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c <= 0x1f || (c >= 0x7f && c <= 0x9f) || c === 0x2028 || c === 0x2029) return true;
  }
  return false;
}

/** Escapes % _ and \ so the text can be used inside an ILIKE pattern. */
export function likeEscape(s: string): string {
  return s.replace(/[\\%_]/g, (m) => '\\' + m);
}

export function clampInt(v: unknown, def: number, min: number, max: number): number {
  const n = typeof v === 'string' && /^-?\d+$/.test(v) ? Number(v) : typeof v === 'number' ? v : NaN;
  if (!Number.isFinite(n)) return def;
  return Math.min(max, Math.max(min, Math.trunc(n)));
}

/** Runs the function and logs a failure instead of throwing. For work after the answer was sent. */
export function safely(log: { error: (o: unknown, m: string) => void }, what: string, fn: () => Promise<void> | void): void {
  try {
    const p = fn();
    if (p && typeof (p as Promise<void>).catch === 'function') {
      (p as Promise<void>).catch((err) => log.error({ err }, what));
    }
  } catch (err) {
    log.error({ err }, what);
  }
}

export function isoTime(ms: number): string {
  return new Date(ms).toISOString();
}
