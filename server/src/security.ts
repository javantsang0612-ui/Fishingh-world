// Rate limiting, the same-origin check and the security headers.

import type { FastifyReply, FastifyRequest } from 'fastify';
import type { Config } from './config.js';
import { CSRF_HEADER } from '../../shared/api-types.js';

/** A fixed-window counter per key. */
export class RateLimiter {
  private readonly hits = new Map<string, { count: number; resetAt: number }>();

  constructor(
    private readonly limit: number,
    private readonly windowMs: number,
  ) {}

  /** Counts one request. Returns 0 when allowed, otherwise the milliseconds to wait. */
  take(key: string, now: number): number {
    const e = this.hits.get(key);
    if (!e || e.resetAt <= now) {
      this.hits.set(key, { count: 1, resetAt: now + this.windowMs });
      return 0;
    }
    if (e.count >= this.limit) return e.resetAt - now;
    e.count++;
    return 0;
  }

  sweep(now: number): void {
    for (const [k, e] of this.hits) if (e.resetAt <= now) this.hits.delete(k);
  }
}

/**
 * Failed-login throttle with growing delays, kept per key (an IP or a username).
 * The first `free` failures cost nothing; each one after that locks the key for
 * 1 s, 2 s, 4 s ... up to `maxDelayMs` (or the smaller cap given to `fail`). A key is forgotten
 * an hour after its last failure.
 *
 * Callers count an attempt with `fail` before they await anything and `clear` the key when it
 * succeeds, so parallel attempts all see each other. `begin`/`end` track the checks still running
 * per key, so a caller can refuse a burst instead of evaluating it at once.
 */
export class LoginThrottle {
  private readonly entries = new Map<string, { failures: number; lockedUntil: number; lastFailure: number }>();
  private readonly running = new Map<string, number>();
  private static readonly FORGET_MS = 60 * 60_000;

  constructor(private readonly maxDelayMs: number) {}

  /** Password checks of the key that have started and not ended yet. */
  pending(key: string): number {
    return this.running.get(key) ?? 0;
  }

  begin(key: string): void {
    this.running.set(key, this.pending(key) + 1);
  }

  end(key: string): void {
    const n = this.pending(key) - 1;
    if (n > 0) this.running.set(key, n);
    else this.running.delete(key);
  }

  /** Milliseconds the key is still locked for (0 = may try). */
  lockedFor(key: string, now: number): number {
    const e = this.entries.get(key);
    if (!e) return 0;
    if (now - e.lastFailure > LoginThrottle.FORGET_MS) {
      this.entries.delete(key);
      return 0;
    }
    return Math.max(0, e.lockedUntil - now);
  }

  fail(key: string, free: number, now: number, maxDelayMs = this.maxDelayMs): void {
    let e = this.entries.get(key);
    if (!e || now - e.lastFailure > LoginThrottle.FORGET_MS) {
      e = { failures: 0, lockedUntil: 0, lastFailure: now };
      this.entries.set(key, e);
    }
    e.failures++;
    e.lastFailure = now;
    const over = e.failures - free;
    if (over >= 0) {
      const delay = Math.min(maxDelayMs, this.maxDelayMs, 1000 * 2 ** Math.min(over, 30));
      e.lockedUntil = now + delay;
    }
  }

  clear(key: string): void {
    this.entries.delete(key);
  }

  sweep(now: number): void {
    for (const [k, e] of this.entries) {
      if (now - e.lastFailure > LoginThrottle.FORGET_MS) this.entries.delete(k);
    }
  }
}

/** At most one per second and five per ten seconds, per key. Used for chat and server commands. */
export class ChatLimiter {
  private readonly sent = new Map<string, number[]>();

  /** Returns 0 and records the send when allowed, otherwise the milliseconds to wait. */
  take(key: string, now: number): number {
    const list = (this.sent.get(key) ?? []).filter((t) => now - t < 10_000);
    const last = list[list.length - 1];
    let wait = 0;
    if (last !== undefined && now - last < 1000) wait = 1000 - (now - last);
    if (list.length >= 5) wait = Math.max(wait, 10_000 - (now - list[0]!));
    if (wait > 0) {
      this.sent.set(key, list);
      return wait;
    }
    list.push(now);
    this.sent.set(key, list);
    return 0;
  }

  /** Takes back the newest recorded send (the command was refused after all). */
  undo(key: string): void {
    this.sent.get(key)?.pop();
  }

  sweep(now: number): void {
    for (const [k, list] of this.sent) {
      if (list.every((t) => now - t >= 10_000)) this.sent.delete(k);
    }
  }
}

function hostOf(req: FastifyRequest): string {
  return String(req.headers.host ?? '').toLowerCase();
}

/**
 * True when the request comes from our own website.
 * With PUBLIC_ORIGIN set, the Origin header must equal it. Without it (development), the Origin's
 * host must be the host the request was sent to.
 */
export function originMatches(config: Config, req: FastifyRequest, origin: string): boolean {
  let o: URL;
  try {
    o = new URL(origin);
  } catch {
    return false;
  }
  if (o.protocol !== 'https:' && o.protocol !== 'http:') return false;
  if (config.publicOrigin) return o.origin === config.publicOrigin;
  return o.host.toLowerCase() === hostOf(req) && hostOf(req) !== '';
}

/**
 * The rule for state-changing dashboard requests: a same-origin Origin header, or, when the client
 * sends no Origin at all, the X-Requested-With: autofish header (a browser cannot add that header
 * to a cross-site request without a CORS preflight, and this server answers none).
 */
export function isSameOriginRequest(config: Config, req: FastifyRequest): boolean {
  const origin = req.headers.origin;
  if (typeof origin === 'string' && origin !== '') {
    return originMatches(config, req, origin);
  }
  const xrw = req.headers[CSRF_HEADER.name.toLowerCase()];
  return typeof xrw === 'string' && xrw.toLowerCase() === CSRF_HEADER.value;
}

export function isHttps(config: Config): boolean {
  return config.publicOrigin !== null && config.publicOrigin.startsWith('https://');
}

/** Security headers for every response. */
export function applySecurityHeaders(config: Config, req: FastifyRequest, reply: FastifyReply): void {
  const host = config.publicOrigin ? new URL(config.publicOrigin).host : hostOf(req);
  // Only characters a host may contain go into the policy.
  const safeHost = /^[a-z0-9.\-:[\]]+$/i.test(host) ? host : '';
  const connect = safeHost ? `'self' ws://${safeHost} wss://${safeHost}` : `'self'`;
  reply.header(
    'Content-Security-Policy',
    [
      `default-src 'self'`,
      `script-src 'self'`,
      `style-src 'self'`,
      `img-src 'self' blob: data:`,
      `font-src 'self'`,
      `connect-src ${connect}`,
      `object-src 'none'`,
      `base-uri 'self'`,
      `form-action 'self'`,
      `frame-ancestors 'none'`,
    ].join('; '),
  );
  reply.header('X-Content-Type-Options', 'nosniff');
  reply.header('Referrer-Policy', 'no-referrer');
  reply.header('X-Frame-Options', 'DENY');
  reply.header('Cross-Origin-Opener-Policy', 'same-origin');
  reply.header('Cross-Origin-Resource-Policy', 'same-origin');
  reply.header('Permissions-Policy', 'camera=(), microphone=(), geolocation=()');
  if (isHttps(config)) {
    reply.header('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
  }
}

export function parseCookies(header: string | undefined): Record<string, string> {
  const out: Record<string, string> = {};
  if (!header) return out;
  for (const part of header.split(';')) {
    const i = part.indexOf('=');
    if (i < 0) continue;
    const k = part.slice(0, i).trim();
    const v = part.slice(i + 1).trim();
    if (k && !(k in out)) out[k] = v;
  }
  return out;
}
