import fs from 'node:fs';
import path from 'node:path';
import pg from 'pg';
import type { Config } from './config.js';
import { serverRoot } from './paths.js';

// BIGINT columns hold milliseconds and counters, all far below 2^53: read them as numbers.
// NUMERIC (money, tokens) stays a string.
pg.types.setTypeParser(20, (v) => Number(v));

export type Queryable = Pick<pg.PoolClient, 'query'>;

export class Db {
  constructor(public readonly pool: pg.Pool) {}

  async query<R extends pg.QueryResultRow = pg.QueryResultRow>(
    text: string,
    params?: unknown[],
  ): Promise<pg.QueryResult<R>> {
    return this.pool.query<R>(text, params as unknown[]);
  }

  async rows<R extends pg.QueryResultRow = pg.QueryResultRow>(text: string, params?: unknown[]): Promise<R[]> {
    return (await this.pool.query<R>(text, params as unknown[])).rows;
  }

  async one<R extends pg.QueryResultRow = pg.QueryResultRow>(text: string, params?: unknown[]): Promise<R | null> {
    return (await this.pool.query<R>(text, params as unknown[])).rows[0] ?? null;
  }

  /** Runs the function inside one transaction. */
  async tx<T>(fn: (c: pg.PoolClient) => Promise<T>): Promise<T> {
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN');
      const result = await fn(client);
      await client.query('COMMIT');
      return result;
    } catch (err) {
      try {
        await client.query('ROLLBACK');
      } catch {
        // the connection is gone; the original error is the one that matters
      }
      throw err;
    } finally {
      client.release();
    }
  }

  async close(): Promise<void> {
    await this.pool.end();
  }
}

function isLocalHost(host: string): boolean {
  return host === 'localhost' || host === '127.0.0.1' || host === '::1' || host === '[::1]' || host === '';
}

/**
 * Builds the pool options. DATABASE_SSL decides TLS, not the URL:
 *  - disable: no TLS
 *  - require: TLS, the certificate chain is not verified (the meaning of libpq's sslmode=require)
 *  - auto:    no TLS for a local host; verified TLS otherwise. `sslmode=disable` or
 *             `sslmode=no-verify` in the URL is respected.
 */
export function poolOptions(databaseUrl: string, mode: Config['databaseSsl']): pg.PoolConfig {
  const url = new URL(databaseUrl);
  const sslmode = url.searchParams.get('sslmode');
  // pg would apply its own reading of these; we decide here.
  for (const p of ['sslmode', 'ssl', 'sslcert', 'sslkey', 'sslrootcert', 'channel_binding']) {
    url.searchParams.delete(p);
  }
  let ssl: pg.PoolConfig['ssl'] = false;
  if (mode === 'require') {
    ssl = { rejectUnauthorized: false };
  } else if (mode === 'auto') {
    if (sslmode === 'disable') ssl = false;
    else if (sslmode === 'no-verify') ssl = { rejectUnauthorized: false };
    else ssl = isLocalHost(url.hostname) ? false : { rejectUnauthorized: true };
  }
  return {
    connectionString: url.toString(),
    ssl,
    max: 10,
    idleTimeoutMillis: 30_000,
    connectionTimeoutMillis: 10_000,
    application_name: 'world-autofish',
  };
}

export function createDb(config: Pick<Config, 'databaseUrl' | 'databaseSsl'>, onError: (err: Error) => void): Db {
  const pool = new pg.Pool(poolOptions(config.databaseUrl, config.databaseSsl));
  // An idle client that loses its connection must not crash the process.
  pool.on('error', onError);
  return new Db(pool);
}

/**
 * Applies every migration in migrations/ that is not recorded in schema_migrations yet.
 * All pending files run in one transaction; a lock keeps two starting processes apart.
 * Returns the names that were applied.
 */
export async function migrate(db: Db, dir: string = path.join(serverRoot(), 'migrations')): Promise<string[]> {
  const files = fs
    .readdirSync(dir)
    .filter((f) => /^\d{3}_[A-Za-z0-9_]+\.sql$/.test(f))
    .sort();
  return db.tx(async (c) => {
    await c.query('SELECT pg_advisory_xact_lock(727274001)');
    await c.query(
      `CREATE TABLE IF NOT EXISTS schema_migrations (
         name TEXT PRIMARY KEY,
         applied_at BIGINT NOT NULL
       )`,
    );
    const done = new Set((await c.query<{ name: string }>('SELECT name FROM schema_migrations')).rows.map((r) => r.name));
    const applied: string[] = [];
    for (const file of files) {
      if (done.has(file)) continue;
      const sql = fs.readFileSync(path.join(dir, file), 'utf8');
      await c.query(sql);
      await c.query('INSERT INTO schema_migrations (name, applied_at) VALUES ($1, $2)', [file, Date.now()]);
      applied.push(file);
    }
    return applied;
  });
}
