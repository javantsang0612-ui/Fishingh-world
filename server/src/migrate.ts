// Applies pending database migrations and exits. (The server also does this when it starts.)

import { ConfigError, loadConfig } from './config.js';
import { createDb, migrate } from './db.js';

async function main(): Promise<void> {
  const config = loadConfig();
  const db = createDb(config, (err) => console.error(`Database connection error: ${err.message}`));
  try {
    const applied = await migrate(db);
    console.log(applied.length > 0 ? `Applied: ${applied.join(', ')}` : 'Nothing to do: the database is up to date.');
  } finally {
    await db.close();
  }
}

main().catch((err) => {
  console.error(err instanceof ConfigError ? `Configuration error: ${err.message}` : `Migration failed: ${(err as Error).message}`);
  process.exit(1);
});
