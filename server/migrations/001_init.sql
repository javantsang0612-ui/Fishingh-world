-- World Autofish Cloud: first schema.
-- Every time column is UTC milliseconds since the Unix epoch (BIGINT).
-- Money and token amounts are NUMERIC: they reach the trillions and may have decimals.

CREATE TABLE users (
  id                  UUID PRIMARY KEY,
  username            TEXT NOT NULL,
  username_lower      TEXT NOT NULL UNIQUE,
  password_hash       TEXT NOT NULL,
  created_at          BIGINT NOT NULL,
  password_changed_at BIGINT NOT NULL
);

-- One private owner account: a second row can never be inserted.
CREATE UNIQUE INDEX users_single_owner ON users ((TRUE));

CREATE TABLE auth_sessions (
  id_hash      BYTEA PRIMARY KEY,            -- SHA-256 of the cookie value
  user_id      UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at   BIGINT NOT NULL,
  last_used_at BIGINT NOT NULL,
  expires_at   BIGINT NOT NULL,              -- absolute maximum
  ip           TEXT,
  user_agent   TEXT
);
CREATE INDEX auth_sessions_user ON auth_sessions (user_id);

CREATE TABLE user_settings (
  user_id             UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  data                JSONB NOT NULL DEFAULT '{}'::jsonb,
  discord_webhook_url TEXT,
  updated_at          BIGINT NOT NULL
);

CREATE TABLE devices (
  id               UUID PRIMARY KEY,
  user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name             TEXT NOT NULL,
  token_hash       BYTEA NOT NULL UNIQUE,    -- SHA-256 of the device token
  mod_version      TEXT,
  install_id       TEXT,
  tracker_id       TEXT,
  created_at       BIGINT NOT NULL,
  last_seen_at     BIGINT,
  revoked_at       BIGINT,
  state            JSONB,                    -- last state snapshot
  state_at         BIGINT,                   -- when it arrived
  last_command_seq BIGINT NOT NULL DEFAULT 0
);
CREATE INDEX devices_user ON devices (user_id);

CREATE TABLE pairing_codes (
  id         UUID PRIMARY KEY,
  user_id    UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  code_hash  BYTEA NOT NULL UNIQUE,          -- SHA-256 of the 8 characters
  created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  used_at    BIGINT,
  device_id  UUID REFERENCES devices(id) ON DELETE SET NULL
);
CREATE INDEX pairing_codes_user ON pairing_codes (user_id);

-- Lifetime counters at one moment, plus what was earned since the previous sample of the same
-- tracker (and installation). Historical figures are sums of the d_ columns.
CREATE TABLE samples (
  id            BIGSERIAL PRIMARY KEY,
  device_id     UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  uid           TEXT NOT NULL,               -- the event id from the mod
  install_id    TEXT NOT NULL,
  seq           BIGINT NOT NULL,
  ts            BIGINT NOT NULL,
  received_at   BIGINT NOT NULL,
  tracker_id    TEXT NOT NULL,
  session_id    TEXT,
  money         NUMERIC NOT NULL,
  tokens        NUMERIC NOT NULL,
  fish          BIGINT NOT NULL,
  sold          BIGINT NOT NULL,
  fishing_sec   BIGINT NOT NULL,
  d_money       NUMERIC NOT NULL DEFAULT 0,
  d_tokens      NUMERIC NOT NULL DEFAULT 0,
  d_fish        BIGINT NOT NULL DEFAULT 0,
  d_sold        BIGINT NOT NULL DEFAULT 0,
  d_fishing_sec BIGINT NOT NULL DEFAULT 0,
  status        TEXT,
  island        TEXT,
  inv_used      INTEGER,
  inv_total     INTEGER,
  UNIQUE (device_id, uid)
);
CREATE INDEX samples_stream ON samples (device_id, tracker_id, install_id, seq);
CREATE INDEX samples_device_ts ON samples (device_id, ts);
CREATE INDEX samples_session ON samples (device_id, session_id, ts) WHERE session_id IS NOT NULL;

-- One row per fishing session: the session event with the highest seq wins.
CREATE TABLE fishing_sessions (
  device_id       UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  session_id      TEXT NOT NULL,
  seq             BIGINT NOT NULL,           -- seq of the event this row was taken from
  started_at      BIGINT NOT NULL,
  ended_at        BIGINT,
  duration_sec    BIGINT NOT NULL,
  active_sec      BIGINT NOT NULL,
  idle_sec        BIGINT NOT NULL,
  money           NUMERIC NOT NULL,
  tokens          NUMERIC NOT NULL,
  fish            BIGINT NOT NULL,
  sold            BIGINT NOT NULL,
  island_switches BIGINT NOT NULL,
  end_reason      TEXT,
  updated_at      BIGINT NOT NULL,           -- ts of that event
  PRIMARY KEY (device_id, session_id)
);
CREATE INDEX fishing_sessions_started ON fishing_sessions (device_id, started_at);

-- One row per session event: the event uid (so a repeated event stores nothing twice) and what
-- that event added to the session's time counters. Active and idle time per period are sums of these.
CREATE TABLE session_ticks (
  id                BIGSERIAL PRIMARY KEY,
  device_id         UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  uid               TEXT NOT NULL,
  seq               BIGINT NOT NULL,
  ts                BIGINT NOT NULL,
  session_id        TEXT NOT NULL,
  d_duration_sec    BIGINT NOT NULL DEFAULT 0,
  d_active_sec      BIGINT NOT NULL DEFAULT 0,
  d_idle_sec        BIGINT NOT NULL DEFAULT 0,
  d_island_switches BIGINT NOT NULL DEFAULT 0,
  UNIQUE (device_id, uid)
);
CREATE INDEX session_ticks_device_ts ON session_ticks (device_id, ts);

CREATE TABLE activity (
  id        BIGSERIAL PRIMARY KEY,
  device_id UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  uid       TEXT NOT NULL,                   -- event id from the mod, or "srv:..." for backend lines
  seq       BIGINT,
  ts        BIGINT NOT NULL,
  kind      TEXT NOT NULL,
  level     TEXT NOT NULL,
  text      TEXT NOT NULL,
  extra     JSONB,
  source    TEXT NOT NULL,                   -- 'mod' | 'server'
  UNIQUE (device_id, uid)
);
CREATE INDEX activity_device_ts ON activity (device_id, ts DESC, id DESC);

CREATE TABLE chat_messages (
  id        BIGSERIAL PRIMARY KEY,
  device_id UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  uid       TEXT NOT NULL,
  seq       BIGINT,
  ts        BIGINT NOT NULL,
  kind      TEXT NOT NULL,                   -- 'player' | 'system' | 'mod'
  sender    TEXT,
  text      TEXT NOT NULL,
  spans     JSONB,
  UNIQUE (device_id, uid)
);
CREATE INDEX chat_device_ts ON chat_messages (device_id, ts DESC, id DESC);

-- Remote commands: also the audit log.
CREATE TABLE commands (
  id           UUID PRIMARY KEY,
  device_id    UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  user_id      UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  seq          BIGINT NOT NULL,
  type         TEXT NOT NULL,
  args         JSONB NOT NULL DEFAULT '{}'::jsonb,
  status       TEXT NOT NULL,                -- pending | received | executing | completed | failed
  message      TEXT,
  created_at   BIGINT NOT NULL,              -- issuedAt
  expires_at   BIGINT NOT NULL,
  sent_at      BIGINT,
  received_at  BIGINT,
  executing_at BIGINT,
  finished_at  BIGINT,
  ip           TEXT,
  user_agent   TEXT,
  UNIQUE (device_id, seq)
);
CREATE INDEX commands_device_created ON commands (device_id, created_at DESC);
CREATE INDEX commands_unfinished ON commands (device_id)
  WHERE status IN ('pending', 'received', 'executing');

CREATE TABLE screenshots (
  id           UUID PRIMARY KEY,             -- made by the mod
  device_id    UUID NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  taken_at     BIGINT NOT NULL,
  received_at  BIGINT NOT NULL,
  reason       TEXT NOT NULL,                -- 'auto' | 'manual'
  command_id   UUID,
  status       TEXT,
  island       TEXT,
  session_sec  BIGINT,
  money        NUMERIC,
  tokens       NUMERIC,
  width        INTEGER,
  height       INTEGER,
  content_type TEXT NOT NULL,
  size_bytes   INTEGER NOT NULL,
  storage      TEXT NOT NULL,                -- 'db' | 's3'
  storage_key  TEXT NOT NULL
);
CREATE INDEX screenshots_device_taken ON screenshots (device_id, taken_at DESC);

-- Image bytes for the 'db' storage driver.
CREATE TABLE screenshot_blobs (
  storage_key TEXT PRIMARY KEY,
  data        BYTEA NOT NULL
);
