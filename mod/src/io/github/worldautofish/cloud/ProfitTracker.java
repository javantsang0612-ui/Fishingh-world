package io.github.worldautofish.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * The profit tracker: turns what the server's scoreboard shows into totals that only ever grow,
 * across scoreboard resets, island changes and restarts of Minecraft, and keeps the record of the
 * current fishing session.
 *
 * <p>How a scoreboard reading is used (money and tokens each on their own, by the same rules):
 * <ul>
 * <li>A value counts only once the same value was read twice in a row, so a line caught half
 * updated is never used. Feed a reading about once a second.</li>
 * <li>The first reading, the first after {@link #freshConnection}, after {@link #disconnected}
 * and after a restart only sets the starting point. A starting balance is never earnings.</li>
 * <li>A higher value: the difference is earned.</li>
 * <li>A lower value within 120 s after {@link #islandChanged}, or followed by
 * {@link #islandChanged} within 20 s: the scoreboard started again. The new value is what was
 * earned since, and a "scoreboard_reset" activity goes out. One island change confirms one reset.</li>
 * <li>Any other lower value could be spending or anything else: nothing is added, the new value
 * becomes the starting point, and an "ambiguous_reading" activity goes out with both values.</li>
 * <li>A missing value changes nothing.</li>
 * <li>When the value comes from a different scoreboard line than before (say "Balance" instead
 * of "Money made", as some islands or the spot where fish are sold show), it is a different
 * amount: it only sets a new starting point, nothing is added, and a "source_changed" activity
 * goes out. Without this, the jump from one line to the other was taken for earnings (the
 * whole balance at once).</li>
 * </ul>
 * The lifetime totals count everything the scoreboard gained while the tracker was fed, with or
 * without an open session; the session figures count what was gained while the session was open.
 *
 * <p>Everything is deterministic: the caller passes the time (ms since the epoch) to every call.
 *
 * <p>Threads: all methods are synchronized and quick, and are meant for the game thread. The
 * listener is called on the calling thread. The file is written through the executor given to
 * {@link #open(Path, long, Executor)} or {@link #setWriter}: pass one that runs on a worker thread
 * (for example {@link CloudLink#diskExecutor()}) so the game thread never waits for the disk.
 * Only {@link #open} and {@link #flush} touch the disk on the calling thread.
 */
public final class ProfitTracker {
   public static final String FILE_NAME = "world-autofish-profit.json";
   public static final int FORMAT = 1;
   /** A lower value this soon after an island change is a reset. */
   public static final long RESET_AFTER_ISLAND_MS = 120_000L;
   /** An island change this soon after a lower value makes that drop a reset after all. */
   public static final long ISLAND_AFTER_DROP_MS = 20_000L;
   /** The file is written at most this often while things change (and at once when a session starts or ends). */
   public static final long SAVE_EVERY_MS = 10_000L;
   /** Samples and session records go out this often while a session is open. */
   public static final long REPORT_EVERY_MS = 60_000L;
   /** A gap between two ticks longer than this counts as idle time (the game stood still). */
   public static final long MAX_ACTIVE_GAP_MS = 5_000L;
   /** The end reason of a session that was open when Minecraft went away. */
   public static final String CRASH_REASON = "Minecraft closed or crashed";
   private static final long NEVER = Long.MIN_VALUE;
   private static final long HOUR_MS = 3_600_000L;
   private static final long MINUTE_MS = 60_000L;
   private static final int MAX_UNDELIVERED = 200;
   private static final long MAX_FILE_BYTES = 4L << 20;

   /** Receives what the tracker has to tell the outside world. Called on the thread that called the tracker. */
   public interface Listener {
      /** The lifetime counters at one moment (the protocol's "sample" event). */
      void sample(Sample sample);

      /** The whole record of a session: at its start, every 60 s while it is open, and at its end (the "session" event). */
      void session(SessionRecord record);

      /** A line for the activity feed: "scoreboard_reset" or "ambiguous_reading" (the "activity" event). */
      void activity(Activity activity);
   }

   /**
    * The lifetime counters at one moment.
    *
    * @param sessionId the open session's id, or null
    * @param ts when the sample was taken
    */
   public record Sample(String trackerId, BigDecimal money, BigDecimal tokens, long fish, long sold, long fishingSec, String sessionId, long ts) {
      /**
       * The tracker's part of a "sample" event's data. The game side adds "status", "island",
       * "invUsed" and "invTotal" before it hands the event to {@link CloudLink#event}.
       */
      public JsonObject toJson() {
         JsonObject json = new JsonObject();
         json.addProperty("trackerId", this.trackerId);
         json.addProperty("money", Amounts.plain(this.money));
         json.addProperty("tokens", Amounts.plain(this.tokens));
         json.addProperty("fish", this.fish);
         json.addProperty("sold", this.sold);
         json.addProperty("fishingSec", this.fishingSec);
         json.addProperty("sessionId", this.sessionId);
         return json;
      }
   }

   /**
    * One fishing session. {@code durationSec} is always {@code activeSec + idleSec}.
    *
    * @param endedAt null while the session is open
    * @param endReason null while the session is open
    * @param paused whether the session is paused right now
    * @param ts when this record was made
    */
   public record SessionRecord(
      String sessionId, long startedAt, Long endedAt, long durationSec, long activeSec, long idleSec, BigDecimal money, BigDecimal tokens,
      long fish, long sold, int islandSwitches, String endReason, boolean paused, long ts) {
      /** The data of a "session" event, exactly as PROTOCOL.md section 6 has it. */
      public JsonObject toEventJson() {
         JsonObject json = new JsonObject();
         json.addProperty("sessionId", this.sessionId);
         json.addProperty("startedAt", this.startedAt);
         json.addProperty("endedAt", this.endedAt);
         json.addProperty("durationSec", this.durationSec);
         json.addProperty("activeSec", this.activeSec);
         json.addProperty("idleSec", this.idleSec);
         json.addProperty("money", Amounts.plain(this.money));
         json.addProperty("tokens", Amounts.plain(this.tokens));
         json.addProperty("fish", this.fish);
         json.addProperty("sold", this.sold);
         json.addProperty("islandSwitches", this.islandSwitches);
         json.addProperty("endReason", this.endReason);
         return json;
      }

      /** The "session" part of the state snapshot (PROTOCOL.md section 3). */
      public JsonObject toStateJson() {
         JsonObject json = new JsonObject();
         json.addProperty("id", this.sessionId);
         json.addProperty("startedAt", this.startedAt);
         json.addProperty("durationSec", this.durationSec);
         json.addProperty("activeSec", this.activeSec);
         json.addProperty("idleSec", this.idleSec);
         json.addProperty("money", Amounts.plain(this.money));
         json.addProperty("tokens", Amounts.plain(this.tokens));
         json.addProperty("fish", this.fish);
         json.addProperty("sold", this.sold);
         json.addProperty("islandSwitches", this.islandSwitches);
         return json;
      }
   }

   /**
    * A line for the activity feed.
    *
    * @param kind "scoreboard_reset" or "ambiguous_reading"
    * @param level "info" or "warn"
    * @param extra details: "what" ("money" or "tokens"), "from", "to" and, for a reset, "added"
    */
   public record Activity(String kind, String level, String text, JsonObject extra, long ts) {
      /** The data of an "activity" event. */
      public JsonObject toJson() {
         JsonObject json = new JsonObject();
         json.addProperty("kind", this.kind);
         json.addProperty("level", this.level);
         json.addProperty("text", this.text);
         json.add("extra", this.extra.deepCopy());
         return json;
      }
   }

   /** The lifetime counters. */
   public record Totals(BigDecimal money, BigDecimal tokens, long fish, long sold, long fishingSec, long sessions) {
      /** The "totals" part of the state snapshot. */
      public JsonObject toJson() {
         JsonObject json = new JsonObject();
         json.addProperty("money", Amounts.plain(this.money));
         json.addProperty("tokens", Amounts.plain(this.tokens));
         json.addProperty("fish", this.fish);
         json.addProperty("sold", this.sold);
         json.addProperty("sessions", this.sessions);
         json.addProperty("fishingSec", this.fishingSec);
         return json;
      }
   }

   /**
    * Earning rates. The session rates divide the session's earnings by its duration (all zero
    * without an open session, or in its first second). The rolling rates are what was earned in
    * the last 60 minutes, per hour; while the tracker has watched for less than that, by the time
    * it has watched (at least one minute).
    */
   public record Rates(
      BigDecimal moneyPerHour, BigDecimal moneyPerMinute, BigDecimal tokensPerHour, BigDecimal tokensPerMinute,
      BigDecimal rollingMoneyPerHour, BigDecimal rollingTokensPerHour) {
   }

   /** One of the two amounts followed on the scoreboard. */
   private static final class Meter {
      final String name;
      /** The value earnings are measured from; null before the first reading. */
      BigDecimal last;
      /** The value read last time, waiting to be read once more. */
      BigDecimal candidate;
      boolean needBaseline = true;
      /** A drop that may still turn out to be a reset. */
      long dropAt = NEVER;
      BigDecimal dropFrom;
      BigDecimal dropTo;
      /** The island change that already confirmed a reset of this amount. */
      long usedIslandChangeAt = NEVER;
      /** The words of the scoreboard line the value comes from (numbers left out); null when not known. */
      String line;

      Meter(String name) {
         this.name = name;
      }

      void startOver() {
         this.needBaseline = true;
         this.candidate = null;
         this.dropAt = NEVER;
      }
   }

   private static final class Session {
      String id;
      long startedAt;
      long activeMs;
      long idleMs;
      BigDecimal money = BigDecimal.ZERO;
      BigDecimal tokens = BigDecimal.ZERO;
      long fish;
      long sold;
      int islandSwitches;
      boolean paused;
      Long endedAt;
      String endReason;
   }

   private static final class Bucket {
      final long minute;
      BigDecimal money = BigDecimal.ZERO;
      BigDecimal tokens = BigDecimal.ZERO;

      Bucket(long minute) {
         this.minute = minute;
      }
   }

   private final Path file;
   private volatile Executor writer;
   private final Object writeLock = new Object();
   private long writtenStamp;
   private boolean writeFailureLogged;
   private volatile boolean writeFailed;

   private String trackerId = UUID.randomUUID().toString();
   private BigDecimal lifetimeMoney = BigDecimal.ZERO;
   private BigDecimal lifetimeTokens = BigDecimal.ZERO;
   private long lifetimeFish;
   private long lifetimeSold;
   private long lifetimeFishingMs;
   private long lifetimeSessions;
   private Session session;
   private Session lastSession;
   private final Meter money = new Meter("money");
   private final Meter tokens = new Meter("tokens");
   private String source = CloudSettings.SOURCE_SCOREBOARD;
   private final ArrayDeque<Bucket> rolling = new ArrayDeque<>();
   private long rollingSince = NEVER;
   private long lastIslandChangeAt = NEVER;
   private long lastTickAt = NEVER;
   private long lastSampleAt = NEVER;
   private long lastSessionEventAt = NEVER;
   private long lastSaveAt = NEVER;
   private long lastCatchAt;
   private boolean dirty;
   private boolean countersChanged;
   private long saveStamp;
   private Listener listener;
   private final ArrayDeque<Consumer<Listener>> undelivered = new ArrayDeque<>();

   private ProfitTracker(Path file, Executor writer) {
      this.file = file;
      this.writer = writer == null ? Runnable::run : writer;
   }

   /** Opens the tracker and writes its file on the calling thread whenever a save is due. For tests and tools. */
   public static ProfitTracker open(Path file, long now) {
      return open(file, now, null);
   }

   /**
    * Reads the tracker's file, or starts a new tracker (new trackerId, all counters zero) when
    * there is none. A session the file shows as open is closed with the reason
    * {@link #CRASH_REASON} and the time of the last save as its end. A file that cannot be read
    * is moved aside as {@code <name>.damaged-<time>} and a new tracker starts; this never throws.
    *
    * <p>Touches the disk: call it once at startup. Later saves run on {@code writer}; null means
    * on the calling thread. Set the listener right after opening: what the tracker has to report
    * until then (a session closed here) waits for it.
    */
   public static ProfitTracker open(Path file, long now, Executor writer) {
      ProfitTracker tracker = new ProfitTracker(file, writer);
      boolean existed = false;
      try {
         existed = Files.exists(file);
         if (existed) {
            if (Files.size(file) > MAX_FILE_BYTES) {
               throw new IOException("the file is too large");
            }
            tracker.read(Json.object(Files.readString(file, StandardCharsets.UTF_8)));
         }
      } catch (Exception e) {
         Path aside = AtomicFiles.setAside(file, now);
         CloudLog.warn("The profit tracker's file could not be read (" + CloudLog.describe(e) + "). Starting a new tracker"
            + (aside == null ? "." : "; the old file is kept as " + aside.getFileName() + "."));
         tracker = new ProfitTracker(file, writer);
         existed = false;
      }
      synchronized (tracker) {
         if (tracker.session != null) {
            Session open = tracker.session;
            long savedAt = tracker.lastSaveAt == NEVER ? open.startedAt : tracker.lastSaveAt;
            open.endedAt = Math.max(open.startedAt, savedAt);
            open.endReason = CRASH_REASON;
            open.paused = false;
            tracker.session = null;
            tracker.lastSession = open;
            SessionRecord record = record(open, now);
            tracker.emit(listener -> listener.session(record));
            tracker.dirty = true;
         }
         tracker.lastSaveAt = NEVER;
         if (!existed || tracker.dirty) {
            tracker.save(now, true);
         }
      }
      return tracker;
   }

   // ---------------------------------------------------------------- Wiring

   /**
    * Sets where the file is written from now on: an executor that runs on a worker thread, so the
    * game thread never waits for the disk. Null: on the calling thread. Use this when the executor
    * exists only after the tracker (the link needs the tracker's id first):
    * {@code tracker.setWriter(link.diskExecutor())}.
    */
   public void setWriter(Executor writer) {
      this.writer = writer == null ? Runnable::run : writer;
   }

   /** Sets who hears about samples, sessions and activity. What was held back until now is delivered at once. */
   public synchronized void setListener(Listener listener) {
      this.listener = listener;
      while (listener != null && !this.undelivered.isEmpty()) {
         this.deliver(this.undelivered.poll());
      }
   }

   /** The id of this tracker's data. A new one means the lifetime counters started again from zero. */
   public synchronized String trackerId() {
      return this.trackerId;
   }

   /**
    * Where earnings come from: "scoreboard" (the default) or "chat". With "chat" the scoreboard
    * is still followed, so that switching back counts nothing twice, but only {@link #chatGain}
    * adds earnings.
    */
   public synchronized void setEarningsSource(String source) {
      String wanted = CloudSettings.SOURCE_CHAT.equals(source) ? CloudSettings.SOURCE_CHAT : CloudSettings.SOURCE_SCOREBOARD;
      if (!wanted.equals(this.source)) {
         this.source = wanted;
         this.money.dropAt = NEVER;
         this.tokens.dropAt = NEVER;
         this.dirty = true;
      }
   }

   /** "scoreboard" or "chat". */
   public synchronized String earningsSource() {
      return this.source;
   }

   // ---------------------------------------------------------------- What the game reports

   /**
    * A reading of the scoreboard: the money and token values it shows now. Either may be null
    * (the line is missing or shows no number); null changes nothing.
    */
   public synchronized void reading(long now, BigDecimal money, BigDecimal tokens) {
      this.reading(now, money, tokens, null, null);
   }

   /**
    * A reading of the scoreboard with the lines the values come from ({@code moneyLine} and
    * {@code tokenLine}, null when not known): a value from another line than before is not
    * compared with the one before it.
    */
   public synchronized void reading(long now, BigDecimal money, BigDecimal tokens, String moneyLine, String tokenLine) {
      this.watch(now);
      boolean count = CloudSettings.SOURCE_SCOREBOARD.equals(this.source);
      this.feed(this.money, now, money, moneyLine, count);
      this.feed(this.tokens, now, tokens, tokenLine, count);
   }

   private static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile(
      "[-+]?\\d[\\d.,]*(?:[a-z]{1,2}(?![a-z])|\\s*(?:thousand|million|billion|trillion|quadrillion|quintillion)\\b)?");

   /** The words of a scoreboard line, without its numbers and their suffixes ("Money made: $1.2M" gives "money made"). */
   static String lineWords(String line) {
      if (line == null) {
         return null;
      }
      String text = NUMBER.matcher(Amounts.clean(line).toLowerCase(java.util.Locale.ROOT)).replaceAll(" ");
      text = text.replaceAll("[^\\p{L}]+", " ").strip();
      return text.isEmpty() ? null : text;
   }

   private void feed(Meter meter, long now, BigDecimal raw, String line, boolean count) {
      if (raw == null || raw.signum() < 0) {
         return;
      }
      String words = lineWords(line);
      if (words != null && !words.equals(meter.line)) {
         if (meter.line != null && meter.last != null) {
            // Another line of the scoreboard: another amount. Start again from it, adding nothing.
            JsonObject extra = new JsonObject();
            extra.addProperty("what", meter.name);
            extra.addProperty("fromLine", meter.line);
            extra.addProperty("toLine", words);
            String text = "The scoreboard's " + meter.name + " now comes from another line (\"" + words + "\" instead of \"" + meter.line
               + "\"). Counting starts again from it; the difference between the two is not counted.";
            Activity activity = new Activity("source_changed", "info", text, extra, now);
            this.emit(listener -> listener.activity(activity));
         }
         meter.line = words;
         meter.startOver();
      }
      BigDecimal value = Amounts.normal(raw);
      if (meter.candidate == null || meter.candidate.compareTo(value) != 0) {
         // Seen once. It counts when the next reading shows the same.
         meter.candidate = value;
         return;
      }
      if (meter.needBaseline || meter.last == null) {
         meter.last = value;
         meter.needBaseline = false;
         meter.dropAt = NEVER;
         this.dirty = true;
         return;
      }
      int direction = value.compareTo(meter.last);
      if (direction == 0) {
         return;
      }
      BigDecimal before = meter.last;
      meter.last = value;
      this.dirty = true;
      if (!count) {
         return;
      }
      if (direction > 0) {
         this.earn(meter, now, value.subtract(before));
         return;
      }
      boolean afterIslandChange = this.lastIslandChangeAt != NEVER && now >= this.lastIslandChangeAt
         && now - this.lastIslandChangeAt <= RESET_AFTER_ISLAND_MS && meter.usedIslandChangeAt != this.lastIslandChangeAt;
      if (afterIslandChange) {
         meter.usedIslandChangeAt = this.lastIslandChangeAt;
         meter.dropAt = NEVER;
         this.earn(meter, now, value);
         this.reset(meter, now, before, value);
      } else {
         meter.dropAt = now;
         meter.dropFrom = before;
         meter.dropTo = value;
         JsonObject extra = new JsonObject();
         extra.addProperty("what", meter.name);
         extra.addProperty("from", Amounts.plain(before));
         extra.addProperty("to", Amounts.plain(value));
         String text = "The scoreboard's " + meter.name + " went down from " + Amounts.compact(before) + " to " + Amounts.compact(value)
            + " without an island change. Nothing was added; counting goes on from the new value.";
         Activity activity = new Activity("ambiguous_reading", "warn", text, extra, now);
         this.emit(listener -> listener.activity(activity));
      }
   }

   private void reset(Meter meter, long now, BigDecimal before, BigDecimal value) {
      JsonObject extra = new JsonObject();
      extra.addProperty("what", meter.name);
      extra.addProperty("from", Amounts.plain(before));
      extra.addProperty("to", Amounts.plain(value));
      extra.addProperty("added", Amounts.plain(value));
      String text = "The scoreboard's " + meter.name + " started again after the island change (" + Amounts.compact(before) + " before, "
         + Amounts.compact(value) + " now). The totals carry on.";
      Activity activity = new Activity("scoreboard_reset", "info", text, extra, now);
      this.emit(listener -> listener.activity(activity));
   }

   private void earn(Meter meter, long now, BigDecimal amount) {
      if (amount == null || amount.signum() <= 0) {
         return;
      }
      this.watch(now);
      long minute = Math.floorDiv(now, MINUTE_MS);
      Bucket bucket = this.rolling.peekLast();
      if (bucket == null || bucket.minute != minute) {
         bucket = new Bucket(minute);
         this.rolling.addLast(bucket);
      }
      if (meter == this.money) {
         this.lifetimeMoney = this.lifetimeMoney.add(amount);
         bucket.money = bucket.money.add(amount);
         if (this.session != null) {
            this.session.money = this.session.money.add(amount);
         }
      } else {
         this.lifetimeTokens = this.lifetimeTokens.add(amount);
         bucket.tokens = bucket.tokens.add(amount);
         if (this.session != null) {
            this.session.tokens = this.session.tokens.add(amount);
         }
      }
      this.prune(now);
      this.dirty = true;
      this.countersChanged = true;
   }

   /**
    * The island changed (the ship took the player on, or the server moved the player to another
    * island). Confirms a scoreboard reset near it, counts an island switch for the session and
    * sends a sample.
    */
   public synchronized void islandChanged(long now) {
      this.lastIslandChangeAt = now;
      if (this.session != null) {
         this.session.islandSwitches++;
      }
      for (Meter meter : new Meter[] {this.money, this.tokens}) {
         if (meter.dropAt != NEVER && now >= meter.dropAt && now - meter.dropAt <= ISLAND_AFTER_DROP_MS) {
            // The drop a moment ago was the reset: what the board showed after it was earned since.
            meter.usedIslandChangeAt = now;
            meter.dropAt = NEVER;
            this.earn(meter, now, meter.dropTo);
            this.reset(meter, now, meter.dropFrom, meter.dropTo);
         }
      }
      this.dirty = true;
      this.sendSample(now);
   }

   /** Joined a server anew: whatever the scoreboard shows next is only the new starting point. */
   public synchronized void freshConnection(long now) {
      this.money.startOver();
      this.tokens.startOver();
      this.lastIslandChangeAt = NEVER;
   }

   /** Left the server. Readings stop meaning anything until the next connection. Sessions are ended by the caller. */
   public synchronized void disconnected(long now) {
      this.money.startOver();
      this.tokens.startOver();
      this.lastIslandChangeAt = NEVER;
   }

   /**
    * Earnings read from a chat line. Counted only while the earnings source is "chat"; ignored
    * otherwise. Either amount may be null.
    */
   public synchronized void chatGain(long now, BigDecimal money, BigDecimal tokens) {
      if (!CloudSettings.SOURCE_CHAT.equals(this.source)) {
         return;
      }
      this.earn(this.money, now, money);
      this.earn(this.tokens, now, tokens);
   }

   /** {@code count} fish were caught. */
   public synchronized void caught(long now, int count) {
      if (count <= 0) {
         return;
      }
      this.lifetimeFish += count;
      if (this.session != null) {
         this.session.fish += count;
      }
      this.lastCatchAt = now;
      this.dirty = true;
      this.countersChanged = true;
   }

   /** A sale finished and {@code count} fish were sold. Sends a sample. */
   public synchronized void sold(long now, int count) {
      if (count <= 0) {
         return;
      }
      this.lifetimeSold += count;
      if (this.session != null) {
         this.session.sold += count;
      }
      this.dirty = true;
      this.countersChanged = true;
      this.sendSample(now);
   }

   // ---------------------------------------------------------------- Sessions

   /**
    * Opens a fishing session and returns its id. When one is open already nothing changes and its
    * id is returned. Sends a session record and a sample, and saves at once.
    */
   public synchronized String startSession(long now) {
      if (this.session != null) {
         return this.session.id;
      }
      Session started = new Session();
      started.id = UUID.randomUUID().toString();
      started.startedAt = now;
      this.session = started;
      this.lifetimeSessions++;
      this.lastTickAt = now;
      this.watch(now);
      this.sendSession(now);
      this.sendSample(now);
      this.save(now, false);
      return started.id;
   }

   /**
    * Closes the open session with a reason a person can read ("Stopped in game"). Returns false
    * when none was open. Sends the final session record and a sample, and saves at once.
    */
   public synchronized boolean endSession(long now, String reason) {
      if (this.session == null) {
         return false;
      }
      this.account(now, false);
      Session ended = this.session;
      ended.endedAt = Math.max(now, ended.startedAt);
      ended.endReason = reason == null || reason.isBlank() ? "Stopped" : reason;
      ended.paused = false;
      this.session = null;
      this.lastSession = ended;
      SessionRecord record = record(ended, now);
      this.emit(listener -> listener.session(record));
      this.lastSessionEventAt = now;
      this.sendSample(now);
      this.save(now, false);
      return true;
   }

   /** Pauses or resumes the open session. A paused session stays open; its time counts as idle. Returns false without a session. */
   public synchronized boolean setPaused(long now, boolean paused) {
      if (this.session == null) {
         return false;
      }
      if (this.session.paused != paused) {
         this.account(now, false);
         this.session.paused = paused;
         this.dirty = true;
      }
      return true;
   }

   /** Whether the open session is paused. */
   public synchronized boolean paused() {
      return this.session != null && this.session.paused;
   }

   /** Whether a session is open. */
   public synchronized boolean sessionOpen() {
      return this.session != null;
   }

   /**
    * Sets the open session's figures back to zero: money, tokens, fish, sold, island switches and
    * its clock (it now started at {@code now}); the rolling rate starts again too. The session
    * keeps its id and the lifetime totals stay. Returns false without a session.
    */
   public synchronized boolean resetSession(long now) {
      if (this.session == null) {
         return false;
      }
      Session s = this.session;
      s.startedAt = now;
      s.activeMs = 0L;
      s.idleMs = 0L;
      s.money = BigDecimal.ZERO;
      s.tokens = BigDecimal.ZERO;
      s.fish = 0L;
      s.sold = 0L;
      s.islandSwitches = 0;
      this.lastTickAt = now;
      this.rolling.clear();
      this.rollingSince = now;
      this.sendSession(now);
      this.save(now, false);
      return true;
   }

   /**
    * Moves time on. Call it regularly (every client tick or every second), with {@code active}
    * true while the mod is doing its job: fishing, selling, walking. While a session is open the
    * time since the last tick is added to its active or its idle time (idle when not active, when
    * paused, or when more than {@value #MAX_ACTIVE_GAP_MS} ms passed since the last tick). Also
    * sends the periodic sample and session record and saves when a save is due.
    */
   public synchronized void tick(long now, boolean active) {
      this.watch(now);
      this.account(now, active);
      if (this.session != null && (this.lastSessionEventAt == NEVER || now - this.lastSessionEventAt >= REPORT_EVERY_MS)) {
         this.sendSession(now);
      }
      if ((this.session != null || this.countersChanged) && (this.lastSampleAt == NEVER || now - this.lastSampleAt >= REPORT_EVERY_MS)) {
         this.sendSample(now);
      }
      if (this.writeFailed) {
         this.writeFailed = false;
         this.dirty = true;
      }
      if (this.dirty && (this.lastSaveAt == NEVER || now - this.lastSaveAt >= SAVE_EVERY_MS || now < this.lastSaveAt)) {
         this.save(now, false);
      }
   }

   private void account(long now, boolean active) {
      if (this.session != null && this.lastTickAt != NEVER) {
         long passed = now - this.lastTickAt;
         if (passed > 0L) {
            if (active && !this.session.paused && passed <= MAX_ACTIVE_GAP_MS) {
               this.session.activeMs += passed;
               this.lifetimeFishingMs += passed;
            } else {
               this.session.idleMs += passed;
            }
            this.dirty = true;
         }
      }
      this.lastTickAt = now;
   }

   // ---------------------------------------------------------------- What it knows

   /** The lifetime counters. */
   public synchronized Totals totals() {
      return new Totals(this.lifetimeMoney, this.lifetimeTokens, this.lifetimeFish, this.lifetimeSold, this.lifetimeFishingMs / 1000L, this.lifetimeSessions);
   }

   /** The open session as it stands, or null when none is open. */
   public synchronized SessionRecord session(long now) {
      return this.session == null ? null : record(this.session, now);
   }

   /** The session that ended last (also one closed after a crash), or null. */
   public synchronized SessionRecord lastSession(long now) {
      return this.lastSession == null ? null : record(this.lastSession, now);
   }

   /** The lifetime counters as a sample, without sending it. */
   public synchronized Sample sample(long now) {
      return new Sample(
         this.trackerId, this.lifetimeMoney, this.lifetimeTokens, this.lifetimeFish, this.lifetimeSold, this.lifetimeFishingMs / 1000L,
         this.session == null ? null : this.session.id, now);
   }

   /** The earning rates right now. */
   public synchronized Rates rates(long now) {
      BigDecimal moneyHour = BigDecimal.ZERO;
      BigDecimal moneyMinute = BigDecimal.ZERO;
      BigDecimal tokensHour = BigDecimal.ZERO;
      BigDecimal tokensMinute = BigDecimal.ZERO;
      if (this.session != null) {
         long duration = this.session.activeMs + this.session.idleMs;
         if (duration >= 1000L) {
            moneyHour = per(this.session.money, HOUR_MS, duration);
            moneyMinute = per(this.session.money, MINUTE_MS, duration);
            tokensHour = per(this.session.tokens, HOUR_MS, duration);
            tokensMinute = per(this.session.tokens, MINUTE_MS, duration);
         }
      }
      BigDecimal rollingMoney = BigDecimal.ZERO;
      BigDecimal rollingTokens = BigDecimal.ZERO;
      if (this.rollingSince != NEVER) {
         long firstMinute = Math.floorDiv(now, MINUTE_MS) - 59L;
         BigDecimal moneySum = BigDecimal.ZERO;
         BigDecimal tokenSum = BigDecimal.ZERO;
         for (Bucket bucket : this.rolling) {
            if (bucket.minute >= firstMinute && bucket.minute * MINUTE_MS <= now) {
               moneySum = moneySum.add(bucket.money);
               tokenSum = tokenSum.add(bucket.tokens);
            }
         }
         long window = Math.max(MINUTE_MS, Math.min(HOUR_MS, now - this.rollingSince));
         rollingMoney = per(moneySum, HOUR_MS, window);
         rollingTokens = per(tokenSum, HOUR_MS, window);
      }
      return new Rates(moneyHour, moneyMinute, tokensHour, tokensMinute, rollingMoney, rollingTokens);
   }

   private static BigDecimal per(BigDecimal amount, long unitMs, long durationMs) {
      return Amounts.normal(amount.multiply(BigDecimal.valueOf(unitMs)).divide(BigDecimal.valueOf(durationMs), 2, RoundingMode.DOWN));
   }

   /** The money value the scoreboard showed at the last accepted reading; null before any. */
   public synchronized BigDecimal lastMoneyReading() {
      return this.money.last;
   }

   /** The token value the scoreboard showed at the last accepted reading; null before any. */
   public synchronized BigDecimal lastTokenReading() {
      return this.tokens.last;
   }

   /** When the last fish was caught (ms since the epoch); 0 when never. */
   public synchronized long lastCatchAt() {
      return this.lastCatchAt;
   }

   // ---------------------------------------------------------------- Saving

   /**
    * Writes the file now, on the calling thread, and waits for it. For the moment Minecraft
    * closes; during the game the tracker saves by itself. Never throws.
    */
   public void flush(long now) {
      synchronized (this) {
         this.save(now, true);
      }
   }

   private void save(long now, boolean onThisThread) {
      String text = Json.text(this.toJson(now));
      long stamp = ++this.saveStamp;
      this.dirty = false;
      this.lastSaveAt = now;
      Runnable job = () -> this.write(stamp, text);
      if (onThisThread) {
         job.run();
         return;
      }
      try {
         this.writer.execute(job);
      } catch (RuntimeException e) {
         // The worker is gone (the game is closing): write here rather than lose the save.
         job.run();
      }
   }

   private void write(long stamp, String text) {
      synchronized (this.writeLock) {
         if (stamp < this.writtenStamp) {
            return;
         }
         try {
            AtomicFiles.write(this.file, text.getBytes(StandardCharsets.UTF_8), false);
            this.writtenStamp = stamp;
            this.writeFailureLogged = false;
         } catch (Exception e) {
            this.writeFailed = true;
            if (!this.writeFailureLogged) {
               this.writeFailureLogged = true;
               CloudLog.warn("The profit tracker's file could not be written: " + CloudLog.describe(e));
            }
         }
      }
   }

   private JsonObject toJson(long now) {
      JsonObject json = new JsonObject();
      json.addProperty("format", FORMAT);
      json.addProperty("trackerId", this.trackerId);
      json.addProperty("savedAt", now);
      JsonObject lifetime = new JsonObject();
      lifetime.addProperty("money", Amounts.plain(this.lifetimeMoney));
      lifetime.addProperty("tokens", Amounts.plain(this.lifetimeTokens));
      lifetime.addProperty("fish", this.lifetimeFish);
      lifetime.addProperty("sold", this.lifetimeSold);
      lifetime.addProperty("fishingMs", this.lifetimeFishingMs);
      lifetime.addProperty("sessions", this.lifetimeSessions);
      json.add("lifetime", lifetime);
      json.add("session", sessionJson(this.session));
      json.add("lastSession", sessionJson(this.lastSession));
      JsonObject readings = new JsonObject();
      readings.addProperty("money", Amounts.plain(this.money.last));
      readings.addProperty("tokens", Amounts.plain(this.tokens.last));
      json.add("readings", readings);
      json.addProperty("source", this.source);
      json.addProperty("lastCatchAt", this.lastCatchAt);
      JsonObject rollingJson = new JsonObject();
      if (this.rollingSince != NEVER) {
         rollingJson.addProperty("since", this.rollingSince);
      }
      JsonArray buckets = new JsonArray();
      for (Bucket bucket : this.rolling) {
         JsonObject b = new JsonObject();
         b.addProperty("minute", bucket.minute);
         b.addProperty("money", Amounts.plain(bucket.money));
         b.addProperty("tokens", Amounts.plain(bucket.tokens));
         buckets.add(b);
      }
      rollingJson.add("buckets", buckets);
      json.add("rolling", rollingJson);
      return json;
   }

   private static JsonElement sessionJson(Session s) {
      if (s == null) {
         return JsonNull.INSTANCE;
      }
      JsonObject json = new JsonObject();
      json.addProperty("id", s.id);
      json.addProperty("startedAt", s.startedAt);
      json.addProperty("activeMs", s.activeMs);
      json.addProperty("idleMs", s.idleMs);
      json.addProperty("money", Amounts.plain(s.money));
      json.addProperty("tokens", Amounts.plain(s.tokens));
      json.addProperty("fish", s.fish);
      json.addProperty("sold", s.sold);
      json.addProperty("islandSwitches", s.islandSwitches);
      json.addProperty("paused", s.paused);
      json.addProperty("endedAt", s.endedAt);
      json.addProperty("endReason", s.endReason);
      return json;
   }

   /** Takes over a saved state. Throws when the file is not one this version understands. */
   private void read(JsonObject json) throws IOException {
      if (json == null) {
         throw new IOException("the file is not a JSON object");
      }
      if (Json.number(json, "format", -1L) != FORMAT) {
         throw new IOException("the file has an unknown format version");
      }
      String id = Json.string(json, "trackerId");
      if (!CloudConfig.isUuid(id)) {
         throw new IOException("the file has no tracker id");
      }
      JsonObject lifetime = Json.child(json, "lifetime");
      if (lifetime == null) {
         throw new IOException("the file has no lifetime counters");
      }
      this.trackerId = id;
      this.lifetimeMoney = amount(lifetime, "money", true);
      this.lifetimeTokens = amount(lifetime, "tokens", true);
      this.lifetimeFish = count(lifetime, "fish");
      this.lifetimeSold = count(lifetime, "sold");
      this.lifetimeFishingMs = count(lifetime, "fishingMs");
      this.lifetimeSessions = count(lifetime, "sessions");
      this.session = readSession(Json.child(json, "session"));
      this.lastSession = readSession(Json.child(json, "lastSession"));
      JsonObject readings = Json.child(json, "readings");
      if (readings != null) {
         this.money.last = amount(readings, "money", false);
         this.tokens.last = amount(readings, "tokens", false);
      }
      this.source = CloudSettings.SOURCE_CHAT.equals(Json.string(json, "source")) ? CloudSettings.SOURCE_CHAT : CloudSettings.SOURCE_SCOREBOARD;
      this.lastCatchAt = Math.max(0L, Json.number(json, "lastCatchAt", 0L));
      long savedAt = Json.number(json, "savedAt", NEVER);
      this.lastSaveAt = savedAt;
      JsonObject rollingJson = Json.child(json, "rolling");
      if (rollingJson != null) {
         this.rollingSince = Json.number(rollingJson, "since", NEVER);
         JsonElement buckets = rollingJson.get("buckets");
         if (buckets != null && buckets.isJsonArray()) {
            long previous = Long.MIN_VALUE;
            for (JsonElement element : buckets.getAsJsonArray()) {
               if (!element.isJsonObject() || this.rolling.size() >= 120) {
                  continue;
               }
               JsonObject b = element.getAsJsonObject();
               long minute = Json.number(b, "minute", Long.MIN_VALUE);
               if (minute <= previous) {
                  continue;
               }
               previous = minute;
               Bucket bucket = new Bucket(minute);
               bucket.money = amount(b, "money", true);
               bucket.tokens = amount(b, "tokens", true);
               this.rolling.addLast(bucket);
            }
         }
      }
   }

   private static Session readSession(JsonObject json) throws IOException {
      if (json == null) {
         return null;
      }
      Session s = new Session();
      s.id = Json.string(json, "id");
      if (!CloudConfig.isUuid(s.id)) {
         throw new IOException("a session has no id");
      }
      s.startedAt = Json.number(json, "startedAt", 0L);
      s.activeMs = count(json, "activeMs");
      s.idleMs = count(json, "idleMs");
      s.money = amount(json, "money", true);
      s.tokens = amount(json, "tokens", true);
      s.fish = count(json, "fish");
      s.sold = count(json, "sold");
      s.islandSwitches = (int)Math.min(Integer.MAX_VALUE, count(json, "islandSwitches"));
      s.paused = Json.bool(json, "paused", false);
      long endedAt = Json.number(json, "endedAt", NEVER);
      s.endedAt = endedAt == NEVER ? null : endedAt;
      s.endReason = Json.string(json, "endReason");
      return s;
   }

   private static long count(JsonObject json, String key) throws IOException {
      long value = Json.number(json, key, 0L);
      if (value < 0L) {
         throw new IOException("\"" + key + "\" is negative");
      }
      return value;
   }

   /** A stored amount. A missing one is zero when {@code required}, else null; a negative or unreadable one is an error. */
   private static BigDecimal amount(JsonObject json, String key, boolean required) throws IOException {
      String text = Json.string(json, key);
      if (text == null) {
         return required ? BigDecimal.ZERO : null;
      }
      try {
         BigDecimal value = new BigDecimal(text);
         if (value.signum() < 0 || text.length() > 200) {
            throw new IOException("\"" + key + "\" is not an amount");
         }
         return Amounts.normal(value);
      } catch (NumberFormatException e) {
         throw new IOException("\"" + key + "\" is not an amount");
      }
   }

   // ---------------------------------------------------------------- Inside

   private static SessionRecord record(Session s, long now) {
      long duration = (s.activeMs + s.idleMs) / 1000L;
      long active = Math.min(duration, s.activeMs / 1000L);
      return new SessionRecord(
         s.id, s.startedAt, s.endedAt, duration, active, duration - active, Amounts.normal(s.money), Amounts.normal(s.tokens), s.fish, s.sold,
         s.islandSwitches, s.endReason, s.paused, now);
   }

   /** Notes when the tracker began to watch, for the rolling rate. */
   private void watch(long now) {
      if (this.rollingSince == NEVER || now < this.rollingSince) {
         this.rollingSince = now;
      }
   }

   private void prune(long now) {
      long oldest = Math.floorDiv(now, MINUTE_MS) - 60L;
      while (!this.rolling.isEmpty() && this.rolling.peekFirst().minute < oldest) {
         this.rolling.pollFirst();
      }
   }

   private void sendSample(long now) {
      Sample sample = this.sample(now);
      this.lastSampleAt = now;
      this.countersChanged = false;
      this.emit(listener -> listener.sample(sample));
   }

   private void sendSession(long now) {
      if (this.session == null) {
         return;
      }
      SessionRecord record = record(this.session, now);
      this.lastSessionEventAt = now;
      this.emit(listener -> listener.session(record));
   }

   private void emit(Consumer<Listener> event) {
      if (this.listener != null) {
         this.deliver(event);
         return;
      }
      this.undelivered.addLast(event);
      while (this.undelivered.size() > MAX_UNDELIVERED) {
         this.undelivered.pollFirst();
      }
   }

   private void deliver(Consumer<Listener> event) {
      try {
         event.accept(this.listener);
      } catch (RuntimeException e) {
         CloudLog.warn("A profit tracker listener failed: " + CloudLog.describe(e));
      }
   }
}
