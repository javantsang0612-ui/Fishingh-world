// Builds the one process that serves the REST API, both WebSocket endpoints and the website.

import fs from 'node:fs';
import path from 'node:path';
import Fastify, { type FastifyBaseLogger, type FastifyError, type FastifyInstance, type FastifyRequest } from 'fastify';
import fastifyStatic from '@fastify/static';
import fastifyWebsocket from '@fastify/websocket';
import { pino, type Logger as PinoLogger } from 'pino';
import sjson from 'secure-json-parse';
import { z } from 'zod';
import type { Config } from './config.js';
import { DEFAULT_LIMITS, DEFAULT_TIMINGS, type Ctx, type Limits, type Timings } from './context.js';
import { createDb, migrate } from './db.js';
import { AuthService, registerAuthRoutes } from './auth.js';
import { registerSettingsRoutes, SettingsService } from './settings.js';
import { registerDeviceRoutes } from './devices.js';
import { DeviceHub } from './deviceHub.js';
import { DashboardHub } from './dashboardHub.js';
import { CommandService, registerCommandRoutes } from './commands.js';
import { Notifier } from './notifications.js';
import { ScreenshotStore } from './storage.js';
import { registerScreenshotRoutes } from './screenshots.js';
import { registerReadRoutes } from './read.js';
import { registerExportRoutes } from './export.js';
import { runRetention, scheduleRetention, type RetentionResult } from './retention.js';
import { applySecurityHeaders, isSameOriginRequest, RateLimiter } from './security.js';
import { HttpError, tooMany } from './util.js';
import type { HealthResponse } from '../../shared/api-types.js';

export interface AppOptions {
  config: Config;
  timings?: Partial<Timings>;
  limits?: Partial<Limits>;
  /** Replaces global fetch for outgoing requests (the Discord webhook). */
  fetchImpl?: typeof fetch;
  now?: () => number;
  /** A pino logger, or false for no output. Default: pino at LOG_LEVEL. */
  logger?: PinoLogger | false;
  /** Run the hourly retention job. Default true. */
  retentionJob?: boolean;
}

export interface App {
  fastify: FastifyInstance;
  ctx: Ctx;
  /** Starts listening. Returns the port in use. */
  listen(): Promise<number>;
  /** Stops everything: sockets, timers, the HTTP server, the database pool. */
  close(): Promise<void>;
  runRetention(): Promise<RetentionResult>;
}

export function createLogger(level: string): PinoLogger {
  return pino({
    level,
    // Tokens and session ids travel in these headers. They must never reach the log.
    redact: {
      paths: [
        'req.headers.authorization',
        'req.headers.cookie',
        'headers.authorization',
        'headers.cookie',
        'res.headers["set-cookie"]',
        '*.authorization',
        '*.cookie',
      ],
      censor: '[redacted]',
    },
  });
}

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

function describeZod(err: z.ZodError): string {
  const issue = err.issues[0];
  if (!issue) return 'The request is not valid.';
  const where = issue.path.join('.');
  return where ? `${where}: ${issue.message}` : issue.message;
}

function describeFastifyError(err: FastifyError): string {
  switch (err.code) {
    case 'FST_ERR_CTP_BODY_TOO_LARGE':
      return 'The request body is too large.';
    case 'FST_ERR_CTP_INVALID_MEDIA_TYPE':
      return 'This content type is not supported here.';
    case 'FST_ERR_CTP_INVALID_CONTENT_LENGTH':
      return 'The Content-Length header does not match the body.';
    default:
      return 'The request is not valid.';
  }
}

/**
 * The path a request is routed by. The router decodes percent-escapes before it matches, so
 * `/%61pi/settings` reaches `/api/settings`: the limits and the origin rule must look at the
 * matched API route, not at the raw URL. Anything else (no route, the website's catch-all) uses
 * the decoded path; one that cannot be decoded counts as an API request (the stricter choice).
 */
export function routedPath(req: FastifyRequest): string {
  const routed = req.routeOptions.url;
  if (routed && (routed.startsWith('/api/') || routed.startsWith('/ws/'))) return routed;
  const url = req.url;
  const q = url.indexOf('?');
  const raw = q < 0 ? url : url.slice(0, q);
  try {
    return decodeURIComponent(raw);
  } catch {
    return '/api/';
  }
}

export async function buildApp(opts: AppOptions): Promise<App> {
  const { config } = opts;
  const logger = opts.logger === false ? pino({ level: 'silent' }) : (opts.logger ?? createLogger(config.logLevel));

  const db = createDb(config, (err) => logger.error({ err }, 'Database connection error'));
  try {
    const applied = await migrate(db);
    if (applied.length > 0) logger.info({ applied }, 'Database migrations applied');
  } catch (err) {
    await db.close().catch(() => undefined);
    throw err;
  }

  const fastify: FastifyInstance = Fastify({
    loggerInstance: logger as FastifyBaseLogger,
    trustProxy: config.trustProxy as boolean | string[],
    bodyLimit: 256 * 1024,
    // A slow client must not hold a connection open forever.
    requestTimeout: 30_000,
  });

  // The services refer to each other through ctx, so it is filled in two steps.
  const base: Partial<Ctx> = {
    config,
    db,
    log: fastify.log,
    now: opts.now ?? Date.now,
    timings: { ...DEFAULT_TIMINGS, ...opts.timings },
    limits: { ...DEFAULT_LIMITS, ...opts.limits },
    fetchImpl: opts.fetchImpl ?? ((input, init) => fetch(input, init)),
    shuttingDown: false,
  };
  const ctx = base as Ctx;
  ctx.screenshots = new ScreenshotStore(config, db);
  ctx.settings = new SettingsService(ctx);
  ctx.auth = new AuthService(ctx);
  ctx.devices = new DeviceHub(ctx);
  ctx.dash = new DashboardHub(ctx);
  ctx.commands = new CommandService(ctx);
  ctx.notifier = new Notifier(ctx);

  fastify.decorateRequest('auth', null);
  fastify.decorateRequest('device', null);

  // An empty body with a JSON content type is "no body", not an error.
  fastify.addContentTypeParser('application/json', { parseAs: 'string' }, (_req, body, done) => {
    const text = typeof body === 'string' ? body : body.toString('utf8');
    if (text.trim() === '') return done(null, undefined);
    try {
      done(null, sjson.parse(text, undefined, { protoAction: 'remove', constructorAction: 'remove' }));
    } catch {
      done(new HttpError(400, 'The request body is not valid JSON.'), undefined);
    }
  });

  const generalLimiter = new RateLimiter(ctx.limits.generalPerMin, 60_000);
  const authLimiter = new RateLimiter(ctx.limits.authPerMin, 60_000);
  const sweeper = setInterval(() => {
    const now = ctx.now();
    generalLimiter.sweep(now);
    authLimiter.sweep(now);
    ctx.auth.throttle.sweep(now);
  }, 60_000);
  sweeper.unref();

  fastify.addHook('onRequest', async (req, reply) => {
    applySecurityHeaders(config, req, reply);
    const pathname = routedPath(req);
    if (!pathname.startsWith('/api/') && !pathname.startsWith('/ws/')) return;

    const now = ctx.now();
    let wait = generalLimiter.take(req.ip, now);
    if (wait === 0 && req.method === 'POST' && pathname.startsWith('/api/auth/')) {
      wait = authLimiter.take(req.ip, now);
    }
    if (wait > 0) throw tooMany(wait);

    // The mod's endpoints carry a Bearer token and no cookie, so they need no origin check.
    if (!SAFE_METHODS.has(req.method) && pathname.startsWith('/api/') && !pathname.startsWith('/api/device/')) {
      if (!isSameOriginRequest(config, req)) throw new HttpError(403, 'Request refused: wrong origin.');
    }
  });

  fastify.setErrorHandler((err: FastifyError, req, reply) => {
    if (err instanceof HttpError) {
      for (const [k, v] of Object.entries(err.headers)) reply.header(k, v);
      return reply.code(err.status).send({ error: err.message, ...err.extra });
    }
    if (err instanceof z.ZodError) {
      return reply.code(400).send({ error: describeZod(err) });
    }
    const status = err.statusCode;
    if (typeof status === 'number' && status >= 400 && status < 500) {
      return reply.code(status).send({ error: describeFastifyError(err) });
    }
    req.log.error({ err }, 'Request failed');
    return reply.code(500).send({ error: 'Something went wrong on the server.' });
  });

  await fastify.register(fastifyWebsocket, {
    options: { maxPayload: 2 * 1024 * 1024 },
  });

  fastify.get('/api/health', async (): Promise<HealthResponse> => ({ ok: true, time: ctx.now() }));

  registerAuthRoutes(fastify, ctx);
  registerSettingsRoutes(fastify, ctx);
  registerDeviceRoutes(fastify, ctx);
  registerCommandRoutes(fastify, ctx);
  registerScreenshotRoutes(fastify, ctx);
  registerReadRoutes(fastify, ctx);
  registerExportRoutes(fastify, ctx);
  ctx.devices.register(fastify);
  ctx.dash.register(fastify);

  // The built website, when it is there. Unknown paths get index.html (client-side routes).
  const indexFile = path.join(config.webDist, 'index.html');
  const hasWeb = fs.existsSync(indexFile);
  if (hasWeb) {
    await fastify.register(fastifyStatic, {
      root: config.webDist,
      index: ['index.html'],
      cacheControl: false,
      setHeaders: (res, filePath) => {
        // Vite puts content hashes into the names under assets/: those never change.
        const hashed = filePath.includes(`${path.sep}assets${path.sep}`);
        res.header('Cache-Control', hashed ? 'public, max-age=31536000, immutable' : 'no-cache');
      },
    });
  } else {
    logger.info({ webDist: config.webDist }, 'No built website found; serving the API only');
  }

  fastify.setNotFoundHandler((req, reply) => {
    const pathname = routedPath(req);
    const isApi = pathname.startsWith('/api/') || pathname === '/api' || pathname.startsWith('/ws/');
    const looksLikeFile = /\.[A-Za-z0-9]{1,8}$/.test(pathname);
    if (hasWeb && req.method === 'GET' && !isApi && !looksLikeFile) {
      reply.header('Cache-Control', 'no-cache');
      return reply.type('text/html; charset=utf-8').send(fs.createReadStream(indexFile));
    }
    return reply.code(404).send({ error: 'Not found.' });
  });

  await ctx.auth.init();
  await ctx.commands.failLeftovers();
  ctx.devices.start();
  ctx.dash.start();
  ctx.commands.start();
  const stopRetention = opts.retentionJob === false ? () => undefined : scheduleRetention(ctx);

  let closed = false;
  return {
    fastify,
    ctx,
    async listen(): Promise<number> {
      await fastify.listen({ port: config.port, host: config.host });
      const address = fastify.server.address();
      return typeof address === 'object' && address ? address.port : config.port;
    },
    async close(): Promise<void> {
      if (closed) return;
      closed = true;
      ctx.shuttingDown = true;
      clearInterval(sweeper);
      stopRetention();
      ctx.notifier.stop();
      ctx.dash.stop();
      await ctx.devices.stop();
      ctx.commands.stop();
      await fastify.close();
      ctx.screenshots.close();
      await db.close();
    },
    runRetention: () => runRetention(ctx),
  };
}
