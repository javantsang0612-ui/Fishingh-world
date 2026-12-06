// Where screenshot bytes live. Two drivers behind one interface:
//   db: a BYTEA column in PostgreSQL (the default: no second service to run or pay for)
//   s3: any S3-compatible object store
// The screenshot's metadata is in PostgreSQL in both cases, and each row remembers its driver.

import { DeleteObjectCommand, GetObjectCommand, PutObjectCommand, S3Client } from '@aws-sdk/client-s3';
import type { Config, S3Config } from './config.js';
import type { Db } from './db.js';

export interface BlobDriver {
  readonly kind: 'db' | 's3';
  put(key: string, data: Buffer, contentType: string): Promise<void>;
  /** Null when the object does not exist. */
  get(key: string): Promise<Buffer | null>;
  /** Deleting a missing object is not an error. */
  delete(key: string): Promise<void>;
  close(): void;
}

export class DbBlobDriver implements BlobDriver {
  readonly kind = 'db' as const;

  constructor(private readonly db: Db) {}

  async put(key: string, data: Buffer): Promise<void> {
    await this.db.query(
      `INSERT INTO screenshot_blobs (storage_key, data) VALUES ($1, $2)
       ON CONFLICT (storage_key) DO UPDATE SET data = EXCLUDED.data`,
      [key, data],
    );
  }

  async get(key: string): Promise<Buffer | null> {
    const row = await this.db.one<{ data: Buffer }>('SELECT data FROM screenshot_blobs WHERE storage_key = $1', [key]);
    return row?.data ?? null;
  }

  async delete(key: string): Promise<void> {
    await this.db.query('DELETE FROM screenshot_blobs WHERE storage_key = $1', [key]);
  }

  close(): void {}
}

export class S3BlobDriver implements BlobDriver {
  readonly kind = 's3' as const;
  private readonly client: S3Client;
  private readonly bucket: string;

  constructor(cfg: S3Config) {
    this.bucket = cfg.bucket;
    this.client = new S3Client({
      region: cfg.region,
      ...(cfg.endpoint ? { endpoint: cfg.endpoint } : {}),
      forcePathStyle: cfg.forcePathStyle,
      credentials: { accessKeyId: cfg.accessKeyId, secretAccessKey: cfg.secretAccessKey },
      // Many S3-compatible stores do not understand the newer checksum headers and trailers.
      requestChecksumCalculation: 'WHEN_REQUIRED',
      responseChecksumValidation: 'WHEN_REQUIRED',
      maxAttempts: 2,
    });
  }

  async put(key: string, data: Buffer, contentType: string): Promise<void> {
    await this.client.send(
      new PutObjectCommand({
        Bucket: this.bucket,
        Key: key,
        Body: data,
        ContentType: contentType,
        ContentLength: data.length,
      }),
    );
  }

  async get(key: string): Promise<Buffer | null> {
    try {
      const res = await this.client.send(new GetObjectCommand({ Bucket: this.bucket, Key: key }));
      if (!res.Body) return null;
      return Buffer.from(await res.Body.transformToByteArray());
    } catch (err) {
      const e = err as { name?: string; $metadata?: { httpStatusCode?: number } };
      if (e.name === 'NoSuchKey' || e.$metadata?.httpStatusCode === 404) return null;
      throw err;
    }
  }

  async delete(key: string): Promise<void> {
    await this.client.send(new DeleteObjectCommand({ Bucket: this.bucket, Key: key }));
  }

  close(): void {
    this.client.destroy();
  }
}

/** The driver for new screenshots, plus access to whatever driver an older row was stored with. */
export class ScreenshotStore {
  private readonly drivers = new Map<string, BlobDriver>();
  readonly current: BlobDriver;

  constructor(config: Pick<Config, 'screenshotStorage' | 's3'>, db: Db) {
    const dbDriver = new DbBlobDriver(db);
    this.drivers.set('db', dbDriver);
    if (config.s3) this.drivers.set('s3', new S3BlobDriver(config.s3));
    const current = this.drivers.get(config.screenshotStorage);
    if (!current) throw new Error('SCREENSHOT_STORAGE=s3 needs the S3 settings.');
    this.current = current;
  }

  /** Null when the row's driver is not configured in this process. */
  driver(kind: string): BlobDriver | null {
    return this.drivers.get(kind) ?? null;
  }

  close(): void {
    for (const d of this.drivers.values()) d.close();
  }
}
