// The owner account, password hashing, login sessions and the /api/auth routes.

import crypto from 'node:crypto';
import type { FastifyInstance, FastifyReply, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Ctx } from './context.js';
import { isHttps, LoginThrottle, parseCookies } from './security.js';
import { HttpError, sha256, timingSafeEqualStr, tooMany, uuid } from './util.js';
import type { LoginResponse, MeResponse, OkResponse } from '../../shared/api-types.js';

export const SESSION_COOKIE = 'autofish_session';

const SCRYPT = { N: 32768, r: 8, p: 1, keylen: 64, maxmem: 96 * 1024 * 1024 };
const DAY_MS = 24 * 60 * 60 * 1000;

export interface AuthInfo {
  userId: string;
  username: string;
  /** Hex of the SHA-256 of the session cookie: the key of the session row. */
  sessionKey: string;
}

declare module 'fastify' {
  interface FastifyRequest {
    auth: AuthInfo | null;
  }
}

function scrypt(password: string, salt: Buffer, N: number, r: number, p: number, keylen: number): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    crypto.scrypt(password.normalize('NFKC'), salt, keylen, { N, r, p, maxmem: SCRYPT.maxmem }, (err, key) =>
      err ? reject(err) : resolve(key),
    );
  });
}

/** scrypt with a fresh 16-byte salt. Format: scrypt$N$r$p$salt$hash (base64). */
export async function hashPassword(password: string): Promise<string> {
  const salt = crypto.randomBytes(16);
  const key = await scrypt(password, salt, SCRYPT.N, SCRYPT.r, SCRYPT.p, SCRYPT.keylen);
  return `scrypt$${SCRYPT.N}$${SCRYPT.r}$${SCRYPT.p}$${salt.toString('base64')}$${key.toString('base64')}`;
}

export async function verifyPassword(password: string, stored: string): Promise<boolean> {
  const parts = stored.split('$');
  if (parts.length !== 6 || parts[0] !== 'scrypt') return false;
  const N = Number(parts[1]);
  const r = Number(parts[2]);
  const p = Number(parts[3]);
  const salt = Buffer.from(parts[4]!, 'base64');
  const expected = Buffer.from(parts[5]!, 'base64');
  if (!Number.isInteger(N) || !Number.isInteger(r) || !Number.isInteger(p) || expected.length === 0) return false;
  const key = await scrypt(password, salt, N, r, p, expected.length);
  return crypto.timingSafeEqual(key, expected);
}

const usernameSchema = z
  .string()
  .trim()
  .regex(/^[A-Za-z0-9_.-]{3,32}$/, 'The username must have 3 to 32 letters, digits, dots, dashes or underscores.');
const passwordSchema = z
  .string()
  .min(10, 'The password must have at least 10 characters.')
  .max(200, 'The password must have at most 200 characters.');

const setupSchema = z.object({
  setupToken: z.string().min(1).max(200),
  username: usernameSchema,
  password: passwordSchema,
});
const loginSchema = z.object({
  username: z.string().trim().min(1).max(64),
  password: z.string().min(1).max(200),
});
const passwordChangeSchema = z.object({
  currentPassword: z.string().min(1).max(200),
  newPassword: passwordSchema,
});

/** One throttle key an attempt counts against. */
interface AttemptKey {
  key: string;
  free: number;
  maxDelayMs?: number;
}

export class AuthService {
  /** Made at boot when SETUP_TOKEN is unset and no owner exists; printed once in the log. */
  private bootSetupCode: string | null = null;
  private userExists = false;
  private dummyHash = '';
  readonly throttle: LoginThrottle;

  constructor(private readonly ctx: Ctx) {
    this.throttle = new LoginThrottle(ctx.limits.loginMaxDelayMs);
  }

  async init(): Promise<void> {
    // Verified against when the username is unknown, so both failures take the same time.
    this.dummyHash = await hashPassword(crypto.randomBytes(18).toString('base64'));
    if (await this.hasUser()) return;
    if (this.ctx.config.setupToken) {
      this.ctx.log.info('No owner account yet. Create it on the website with the SETUP_TOKEN you configured.');
    } else {
      this.bootSetupCode = crypto.randomBytes(12).toString('base64url');
      // This is the one place a secret is printed on purpose: it is how the owner gets the code.
      this.ctx.log.info(
        `No owner account yet and SETUP_TOKEN is not set. Setup code for this start: ${this.bootSetupCode}`,
      );
    }
  }

  async hasUser(): Promise<boolean> {
    if (this.userExists) return true;
    const row = await this.ctx.db.one('SELECT 1 FROM users LIMIT 1');
    this.userExists = row !== null;
    return this.userExists;
  }

  private cookie(value: string, maxAgeSec: number): string {
    const parts = [`${SESSION_COOKIE}=${value}`, 'Path=/', 'HttpOnly', 'SameSite=Strict', `Max-Age=${maxAgeSec}`];
    if (isHttps(this.ctx.config)) parts.push('Secure');
    return parts.join('; ');
  }

  setSessionCookie(reply: FastifyReply, value: string): void {
    reply.header('Set-Cookie', this.cookie(value, this.ctx.config.sessionMaxDays * 24 * 60 * 60));
  }

  clearSessionCookie(reply: FastifyReply): void {
    reply.header('Set-Cookie', this.cookie('', 0));
  }

  /** Makes a session and returns the cookie value. Only its SHA-256 is stored. */
  async createSession(userId: string, req: FastifyRequest): Promise<string> {
    const value = crypto.randomBytes(32).toString('base64url');
    const now = this.ctx.now();
    await this.ctx.db.query(
      `INSERT INTO auth_sessions (id_hash, user_id, created_at, last_used_at, expires_at, ip, user_agent)
       VALUES ($1, $2, $3, $3, $4, $5, $6)`,
      [
        sha256(value),
        userId,
        now,
        now + this.ctx.config.sessionMaxDays * DAY_MS,
        req.ip,
        String(req.headers['user-agent'] ?? '').slice(0, 300) || null,
      ],
    );
    return value;
  }

  /** Looks the session up by its key (hex of the hash). Slides the idle expiry. Null when invalid. */
  async checkSession(sessionKey: string): Promise<AuthInfo | null> {
    const now = this.ctx.now();
    const row = await this.ctx.db.one<{
      user_id: string;
      username: string;
      last_used_at: number;
      expires_at: number;
    }>(
      `SELECT s.user_id, u.username, s.last_used_at, s.expires_at
         FROM auth_sessions s JOIN users u ON u.id = s.user_id
        WHERE s.id_hash = $1`,
      [Buffer.from(sessionKey, 'hex')],
    );
    if (!row) return null;
    const idleMs = this.ctx.config.sessionIdleDays * DAY_MS;
    if (now >= row.expires_at || now - row.last_used_at >= idleMs) {
      await this.ctx.db.query('DELETE FROM auth_sessions WHERE id_hash = $1', [Buffer.from(sessionKey, 'hex')]);
      return null;
    }
    if (now - row.last_used_at >= this.ctx.timings.sessionTouchMs) {
      await this.ctx.db.query('UPDATE auth_sessions SET last_used_at = $2 WHERE id_hash = $1', [
        Buffer.from(sessionKey, 'hex'),
        now,
      ]);
    }
    return { userId: row.user_id, username: row.username, sessionKey };
  }

  /** The signed-in user of a request (by its session cookie), or null. */
  async authenticate(req: { headers: FastifyRequest['headers'] }): Promise<AuthInfo | null> {
    const value = parseCookies(req.headers.cookie)[SESSION_COOKIE];
    if (!value || value.length < 20 || value.length > 100) return null;
    return this.checkSession(sha256(value).toString('hex'));
  }

  private setupTokenMatches(given: string): boolean {
    const expected = this.ctx.config.setupToken ?? this.bootSetupCode;
    if (!expected) return false;
    return timingSafeEqualStr(given, expected);
  }

  /**
   * Starts a check of a secret (password, setup code). Refused while a key is locked or already
   * has `loginMaxPendingChecks` checks running. Otherwise the attempt is counted as a failure right
   * away, before anything is awaited, so a burst of parallel attempts cannot all pass the lock
   * check; the caller clears the keys when the secret was right. Returns the function that marks
   * the check as finished.
   */
  private startAttempt(keys: AttemptKey[], now: number): () => void {
    const t = this.throttle;
    const locked = Math.max(0, ...keys.map((k) => t.lockedFor(k.key, now)));
    if (locked > 0) throw tooMany(locked);
    if (keys.some((k) => t.pending(k.key) >= this.ctx.limits.loginMaxPendingChecks)) throw tooMany(1000);
    for (const k of keys) {
      t.fail(k.key, k.free, now, k.maxDelayMs);
      t.begin(k.key);
    }
    return () => {
      for (const k of keys) t.end(k.key);
    };
  }

  async setup(body: z.infer<typeof setupSchema>, req: FastifyRequest): Promise<{ userId: string; username: string }> {
    const ipKey = `ip:${req.ip}`;
    const now = this.ctx.now();
    const locked = this.throttle.lockedFor(ipKey, now);
    if (locked > 0) throw tooMany(locked);
    // Known without a query once the owner exists (init and setup set it).
    if (this.userExists) throw new HttpError(409, 'The owner account already exists. Sign in instead.');
    const done = this.startAttempt([{ key: ipKey, free: this.ctx.limits.loginFreeAttemptsIp }], now);
    try {
      if (await this.hasUser()) throw new HttpError(409, 'The owner account already exists. Sign in instead.');
      if (!this.setupTokenMatches(body.setupToken)) throw new HttpError(403, 'The setup code is not correct.');
      this.throttle.clear(ipKey);
    } finally {
      done();
    }
    const id = uuid();
    const hash = await hashPassword(body.password);
    try {
      await this.ctx.db.query(
        `INSERT INTO users (id, username, username_lower, password_hash, created_at, password_changed_at)
         VALUES ($1, $2, $3, $4, $5, $5)`,
        [id, body.username, body.username.toLowerCase(), hash, now],
      );
    } catch (err) {
      if ((err as { code?: string }).code === '23505') {
        this.userExists = true;
        throw new HttpError(409, 'The owner account already exists. Sign in instead.');
      }
      throw err;
    }
    this.userExists = true;
    this.bootSetupCode = null;
    this.ctx.log.info('The owner account was created.');
    return { userId: id, username: body.username };
  }

  async login(body: z.infer<typeof loginSchema>, req: FastifyRequest): Promise<{ userId: string; username: string }> {
    const now = this.ctx.now();
    const ipKey = `ip:${req.ip}`;
    const userKey = `user:${body.username.toLowerCase().slice(0, 64)}`;
    const { loginFreeAttemptsIp, loginFreeAttemptsUser, loginUserMaxDelayMs } = this.ctx.limits;
    // The long delays stay on the IP. The username lock is short, so failures sent by someone else
    // cannot keep the owner out for long.
    const done = this.startAttempt(
      [
        { key: ipKey, free: loginFreeAttemptsIp },
        { key: userKey, free: loginFreeAttemptsUser, maxDelayMs: loginUserMaxDelayMs },
      ],
      now,
    );
    try {
      const user = await this.ctx.db.one<{ id: string; username: string; password_hash: string }>(
        'SELECT id, username, password_hash FROM users WHERE username_lower = $1',
        [body.username.toLowerCase()],
      );
      // Always one scrypt run, so an unknown user and a wrong password look the same.
      const passwordOk = await verifyPassword(body.password, user?.password_hash ?? this.dummyHash);
      if (!user || !passwordOk) throw new HttpError(401, 'Wrong username or password.');
      this.throttle.clear(ipKey);
      this.throttle.clear(userKey);
      return { userId: user.id, username: user.username };
    } finally {
      done();
    }
  }

  async logout(sessionKey: string): Promise<void> {
    await this.ctx.db.query('DELETE FROM auth_sessions WHERE id_hash = $1', [Buffer.from(sessionKey, 'hex')]);
    this.ctx.dash.closeSession(sessionKey);
  }

  /** Ends every session of the user, except the one given (if any). */
  async logoutAll(userId: string, exceptSessionKey: string | null): Promise<void> {
    if (exceptSessionKey) {
      await this.ctx.db.query('DELETE FROM auth_sessions WHERE user_id = $1 AND id_hash <> $2', [
        userId,
        Buffer.from(exceptSessionKey, 'hex'),
      ]);
    } else {
      await this.ctx.db.query('DELETE FROM auth_sessions WHERE user_id = $1', [userId]);
    }
    this.ctx.dash.closeUser(userId, exceptSessionKey);
  }

  async changePassword(auth: AuthInfo, body: z.infer<typeof passwordChangeSchema>, req: FastifyRequest): Promise<void> {
    const now = this.ctx.now();
    const ipKey = `ip:${req.ip}`;
    const done = this.startAttempt([{ key: ipKey, free: this.ctx.limits.loginFreeAttemptsIp }], now);
    try {
      const user = await this.ctx.db.one<{ password_hash: string }>('SELECT password_hash FROM users WHERE id = $1', [
        auth.userId,
      ]);
      if (!user || !(await verifyPassword(body.currentPassword, user.password_hash))) {
        throw new HttpError(403, 'The current password is not correct.');
      }
      this.throttle.clear(ipKey);
    } finally {
      done();
    }
    const hash = await hashPassword(body.newPassword);
    await this.ctx.db.query('UPDATE users SET password_hash = $2, password_changed_at = $3 WHERE id = $1', [
      auth.userId,
      hash,
      now,
    ]);
    await this.logoutAll(auth.userId, auth.sessionKey);
  }

  async deleteExpiredSessions(): Promise<number> {
    const now = this.ctx.now();
    const res = await this.ctx.db.query('DELETE FROM auth_sessions WHERE expires_at <= $1 OR last_used_at <= $2', [
      now,
      now - this.ctx.config.sessionIdleDays * DAY_MS,
    ]);
    return res.rowCount ?? 0;
  }
}

/** preHandler for routes that need the owner to be signed in. */
export function requireAuth(ctx: Ctx) {
  return async (req: FastifyRequest): Promise<void> => {
    const auth = await ctx.auth.authenticate(req);
    if (!auth) throw new HttpError(401, 'Not signed in.');
    req.auth = auth;
  };
}

/** The signed-in user of a route behind requireAuth. */
export function authOf(req: FastifyRequest): AuthInfo {
  if (!req.auth) throw new HttpError(401, 'Not signed in.');
  return req.auth;
}

export function registerAuthRoutes(app: FastifyInstance, ctx: Ctx): void {
  app.get('/api/auth/me', async (req): Promise<MeResponse> => {
    const auth = await ctx.auth.authenticate(req);
    return {
      setupNeeded: !(await ctx.auth.hasUser()),
      user: auth ? { username: auth.username } : null,
      serverTime: ctx.now(),
    };
  });

  app.post('/api/auth/setup', async (req, reply): Promise<LoginResponse> => {
    const body = setupSchema.parse(req.body);
    const user = await ctx.auth.setup(body, req);
    await ctx.settings.ensure(user.userId);
    ctx.auth.setSessionCookie(reply, await ctx.auth.createSession(user.userId, req));
    return { user: { username: user.username } };
  });

  app.post('/api/auth/login', async (req, reply): Promise<LoginResponse> => {
    const body = loginSchema.parse(req.body);
    const user = await ctx.auth.login(body, req);
    ctx.auth.setSessionCookie(reply, await ctx.auth.createSession(user.userId, req));
    return { user: { username: user.username } };
  });

  // Signing out twice is harmless, so this one does not insist on a valid session.
  app.post('/api/auth/logout', async (req, reply): Promise<OkResponse> => {
    const auth = await ctx.auth.authenticate(req);
    if (auth) await ctx.auth.logout(auth.sessionKey);
    ctx.auth.clearSessionCookie(reply);
    return { ok: true };
  });

  app.post('/api/auth/logout-all', { preHandler: requireAuth(ctx) }, async (req, reply): Promise<OkResponse> => {
    await ctx.auth.logoutAll(authOf(req).userId, null);
    ctx.auth.clearSessionCookie(reply);
    return { ok: true };
  });

  app.post('/api/auth/password', { preHandler: requireAuth(ctx) }, async (req): Promise<OkResponse> => {
    const body = passwordChangeSchema.parse(req.body);
    await ctx.auth.changePassword(authOf(req), body, req);
    return { ok: true };
  });
}
