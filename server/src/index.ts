// Entry point: reads the environment, starts the server, stops cleanly on SIGTERM and SIGINT.

import { buildApp, createLogger } from './app.js';
import { ConfigError, loadConfig } from './config.js';

async function main(): Promise<void> {
  let config;
  try {
    config = loadConfig();
  } catch (err) {
    if (err instanceof ConfigError) {
      console.error(`Configuration error: ${err.message}`);
      process.exit(1);
    }
    throw err;
  }

  const logger = createLogger(config.logLevel);
  const app = await buildApp({ config, logger });
  const port = await app.listen();
  logger.info(
    { port, publicOrigin: config.publicOrigin ?? '(not set: development mode)', screenshots: config.screenshotStorage },
    'World Autofish Cloud is running',
  );
  if (!config.publicOrigin) {
    logger.warn('PUBLIC_ORIGIN is not set. Cookies are not marked Secure. Set it before the server faces the internet.');
  }

  let stopping = false;
  const stop = (signal: string) => {
    if (stopping) return;
    stopping = true;
    logger.info({ signal }, 'Stopping');
    // If something hangs, leave anyway.
    const force = setTimeout(() => process.exit(1), 10_000);
    force.unref();
    app
      .close()
      .then(() => process.exit(0))
      .catch((err) => {
        logger.error({ err }, 'Stopping failed');
        process.exit(1);
      });
  };
  process.on('SIGTERM', () => stop('SIGTERM'));
  process.on('SIGINT', () => stop('SIGINT'));
  process.on('unhandledRejection', (err) => logger.error({ err }, 'Unhandled promise rejection'));
}

main().catch((err) => {
  // Connection strings can carry a password: print the message, not the whole error object.
  console.error(`Could not start: ${(err as Error).message}`);
  process.exit(1);
});
