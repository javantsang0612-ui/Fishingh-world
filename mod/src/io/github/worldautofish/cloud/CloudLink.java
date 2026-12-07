package io.github.worldautofish.cloud;

import com.google.gson.JsonObject;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLException;

/**
 * The mod's connection to the backend (PROTOCOL.md): pairing over HTTPS, the device WebSocket
 * with its heartbeat and reconnects, the state snapshot, the event stream with acknowledgements,
 * remote commands with their replay protection, settings, and screenshot uploads.
 *
 * <p>Threads. Every public method may be called from any thread, the game thread included, and
 * returns at once: none of them waits for the network or the disk (except {@link #close}, which
 * is for the moment the game shuts down). All input and output happens on the link's own daemon
 * threads. Nothing the backend or the network does makes a method throw; when the backend cannot
 * be reached the events stay in the {@link EventBuffer} and are sent later.
 *
 * <p>How the game side uses it, once a second or so on the game thread:
 * {@link #publishState} with the current snapshot, {@link #event} for things that happened,
 * {@link #pollCommand} for commands to run (answering with {@link #commandExecuting},
 * {@link #commandCompleted} or {@link #commandFailed}), {@link #pollSettingsChange} for new
 * settings, and {@link #status} for the HUD and the settings screen.
 *
 * <p>The device token never leaves this package, is never logged, and is not part of
 * {@link #toString} or of any status or error text.
 */
public final class CloudLink {
   /** The protocol version sent in hello. */
   public static final int PROTOCOL = 1;
   /** Reconnect backoff: 1 s, 2 s, 4 s ... capped at 60 s, each with 25 % jitter either way. */
   public static final long BACKOFF_BASE_MS = 1_000L;
   /** The longest wait between two attempts, before jitter. */
   public static final long BACKOFF_CAP_MS = 60_000L;
   /** The jitter: each wait is multiplied by a random factor from 0.75 to 1.25. */
   public static final double BACKOFF_JITTER = 0.25;
   /** The backoff starts again after a connection that stayed up this long. */
   public static final long STABLE_MS = 30_000L;
   /** A ping goes out after this long without sending; the socket is given up after {@link #RECEIVE_TIMEOUT_MS} without receiving. */
   public static final long PING_IDLE_MS = 10_000L;
   /** The socket is given up after this long without receiving anything. */
   public static final long RECEIVE_TIMEOUT_MS = 30_000L;
   /** The state goes out when it changed, at most once in {@link #STATE_MIN_MS}, and at least every {@link #STATE_MAX_MS}. */
   public static final long STATE_MIN_MS = 60_000L;
   /** An unchanged state is sent again after this long. */
   public static final long STATE_MAX_MS = 60_000L;
   /** Close codes of the backend: the token is unknown or revoked; the same device connected elsewhere. */
   public static final int CLOSE_REVOKED = 4401;
   /** Close code: the same device connected again elsewhere. */
   public static final int CLOSE_REPLACED = 4409;
   /** A screenshot upload is tried this many times. */
   public static final int UPLOAD_ATTEMPTS = 3;
   private static final int MAX_MESSAGE_CHARS = 1 << 20;
   private static final int MAX_QUEUED_FRAMES = 8;
   private static final int MAX_SEEN_COMMANDS = 1000;
   private static final int MAX_WAITING_UPLOADS = 3;
   /** More commands than this never wait for the game thread (only "stop" can queue up at all). */
   private static final int MAX_WAITING_COMMANDS = 8;
   private static final int MAX_TEXT = 500;
   private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

   /** What the connection is doing, for the HUD and the settings screen. */
   public enum State {
      /** The online integration is switched off (or the link was not started). */
      DISABLED,
      /** Switched on, but there is no device token yet (or no usable backend address). */
      NOT_PAIRED,
      /** Dialling the backend, or waiting for its welcome. */
      CONNECTING,
      /** The socket is up and the backend said welcome. */
      CONNECTED,
      /** The backend cannot be reached right now; a new attempt follows by itself. */
      OFFLINE,
      /** The backend took this device's access away. It has to be paired again. */
      REVOKED
   }

   /**
    * The link's status. Immutable.
    *
    * @param since when this state began (ms since the epoch); for CONNECTED: connected since then
    * @param retryAt when the next attempt starts (ms since the epoch), 0 when none is planned
    * @param lastError the last problem in plain words, or null
    */
   public record Status(State state, long since, long retryAt, String lastError) {
      /** Seconds until the next attempt; 0 when none is planned or it is due. */
      public long retryInSeconds(long nowMillis) {
         return this.retryAt <= 0L ? 0L : Math.max(0L, (this.retryAt - nowMillis + 999L) / 1000L);
      }

      /** One line for a screen: "Connected", "Offline, next try in 12 s: The backend cannot be reached." */
      public String text(long nowMillis) {
         return switch (this.state) {
            case DISABLED -> "Switched off";
            case NOT_PAIRED -> this.lastError == null ? "Not paired" : "Not paired: " + this.lastError;
            case CONNECTING -> "Connecting";
            case CONNECTED -> "Connected";
            case OFFLINE -> "Offline, next try in " + this.retryInSeconds(nowMillis) + " s" + (this.lastError == null ? "" : ": " + this.lastError);
            case REVOKED -> "Access revoked";
         };
      }
   }

   /** How a pairing or unpairing went, with a message a person can read. */
   public record Result(boolean ok, String message) {
   }

   /** How a screenshot upload went: the screenshot's id when it worked, and a message a person can read. */
   public record ScreenshotResult(boolean ok, String id, String message) {
   }

   /** Every wait the link uses, in ms. The defaults are the protocol's; tests shorten them. */
   static final class Timing {
      long tickMs = 100L;
      long backoffBaseMs = BACKOFF_BASE_MS;
      long backoffCapMs = BACKOFF_CAP_MS;
      long stableMs = STABLE_MS;
      long pingIdleMs = PING_IDLE_MS;
      long receiveTimeoutMs = RECEIVE_TIMEOUT_MS;
      long stateMinMs = STATE_MIN_MS;
      long stateMaxMs = STATE_MAX_MS;
      /** A ping at least this often, so the difference to the backend's clock stays known. */
      long clockPingMs = 60_000L;
      long flushEveryMs = 250L;
      long ackTimeoutMs = 20_000L;
      long connectTimeoutMs = 15_000L;
      long httpTimeoutMs = 20_000L;
      long uploadTimeoutMs = 60_000L;
      long[] uploadBackoffMs = {2_000L, 6_000L};
      /** An accepted command with no final answer from the game side stops counting as running after this long. */
      long commandTimeoutMs = 300_000L;
   }

   private enum Phase {
      IDLE,
      CONNECTING,
      /** The socket is open and hello was sent; waiting for welcome. */
      OPEN,
      READY
   }

   private final CloudConfig config;
   private final EventBuffer buffer;
   private final String modVersion;
   private final String trackerId;
   private final Timing timing;
   private final ScheduledThreadPoolExecutor loop;
   private final ExecutorService httpThreads;
   private final ExecutorService workers;
   private final ThreadPoolExecutor uploader;
   private final ThreadPoolExecutor disk;
   private final HttpClient http;
   private final RateLimiter chatLimiter = RateLimiter.forChat();

   // Shared with other threads.
   private final AtomicReference<String> latestState = new AtomicReference<>();
   private final ConcurrentLinkedQueue<RemoteCommand> commands = new ConcurrentLinkedQueue<>();
   private final AtomicInteger settingsVersion = new AtomicInteger();
   private final AtomicInteger settingsSeen = new AtomicInteger(-1);
   private final AtomicInteger waitingUploads = new AtomicInteger();
   private final AtomicBoolean pairing = new AtomicBoolean();
   private volatile Status status = new Status(State.DISABLED, System.currentTimeMillis(), 0L, null);
   private volatile boolean started;
   private volatile boolean closed;
   private volatile boolean unpairing;
   private volatile long clockOffset;
   private ScheduledFuture<?> ticking;

   // Used on the link's thread only.
   private Phase phase = Phase.IDLE;
   private WebSocket socket;
   private int generation;
   private int attempt;
   private long retryAtMono;
   private long connectStartedMono;
   private long openedAtMono;
   private long lastSentMono;
   private long lastReceivedMono;
   private long lastPingMono;
   private long lastPingTs;
   private final ArrayDeque<String> out = new ArrayDeque<>();
   private boolean sending;
   private String lastStateSent;
   private long lastStateMono;
   private long inFlightFirstSeq;
   private long inFlightLastSeq;
   private long inFlightMono;
   private long highestSentSeq;
   private int frameLimit = EventBuffer.MAX_FRAME_EVENTS;
   private long stuckSeq;
   private int stuckCount;
   private long lastFlushMono;
   private final LinkedHashSet<String> seenCommands = new LinkedHashSet<>();
   private final LinkedHashMap<String, Long> unfinished = new LinkedHashMap<>();
   private final Set<String> unknownTypes = new HashSet<>();
   private String loggedProblem;
   private String tickProblem;

   /**
    * Makes a link. Nothing happens until {@link #start}. Open the profit tracker first (the link
    * sends its id), then hand the tracker this link's {@link #diskExecutor()}.
    *
    * @param config the loaded config; the link saves it after every change it makes
    * @param buffer the opened event buffer; its installId becomes the config's
    * @param modVersion the mod's version, sent to the backend ("1.15.0")
    * @param trackerId the profit tracker's id ({@link ProfitTracker#trackerId}), sent in hello
    */
   public CloudLink(CloudConfig config, EventBuffer buffer, String modVersion, String trackerId) {
      this(config, buffer, modVersion, trackerId, new Timing());
   }

   CloudLink(CloudConfig config, EventBuffer buffer, String modVersion, String trackerId, Timing timing) {
      this.config = config;
      this.buffer = buffer;
      this.modVersion = modVersion == null ? "" : modVersion;
      this.trackerId = trackerId == null ? "" : trackerId;
      this.timing = timing;
      config.setInstallId(buffer.installId());
      this.loop = new ScheduledThreadPoolExecutor(1, threads("World Autofish cloud link"));
      this.loop.setRemoveOnCancelPolicy(true);
      this.httpThreads = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), threads("World Autofish cloud http"));
      this.workers = new ThreadPoolExecutor(0, 4, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), threads("World Autofish cloud worker"));
      this.uploader = single("World Autofish cloud upload");
      this.disk = single("World Autofish cloud disk");
      this.http = HttpClient.newBuilder()
         .version(HttpClient.Version.HTTP_1_1)
         .connectTimeout(Duration.ofMillis(timing.connectTimeoutMs))
         .executor(this.httpThreads)
         .build();
   }

   private static ThreadFactory threads(String name) {
      return runnable -> {
         Thread thread = new Thread(runnable, name);
         thread.setDaemon(true);
         return thread;
      };
   }

   private static ThreadPoolExecutor single(String name) {
      ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), threads(name));
      executor.allowCoreThreadTimeOut(true);
      return executor;
   }

   // ---------------------------------------------------------------- Switching on and off

   /** Starts the link: it connects whenever it is switched on in the config and paired. Calling it again does nothing. */
   public synchronized void start() {
      if (this.started || this.closed) {
         return;
      }
      this.started = true;
      this.ticking = this.loop.scheduleWithFixedDelay(this::tick, 0L, this.timing.tickMs, TimeUnit.MILLISECONDS);
   }

   /** Whether the link was started and not stopped since (the settings screen's Disconnect stops it). */
   public boolean isStarted() {
      return this.started;
   }

   /** Stops the link: the socket is closed and what is unsaved is written, on the link's thread. {@link #start} starts it again. */
   public synchronized void stop() {
      if (!this.started) {
         return;
      }
      this.started = false;
      if (this.ticking != null) {
         this.ticking.cancel(false);
         this.ticking = null;
      }
      this.run(() -> {
         this.tick();
         this.buffer.flush();
         this.config.saveIfChanged();
      });
   }

   /**
    * Stops the link for good and writes what is unsaved. Waits up to {@code waitMillis} for that;
    * this is the one call that may wait, for the moment the game shuts down.
    */
   public void close(long waitMillis) {
      synchronized (this) {
         if (this.closed) {
            return;
         }
         this.stop();
         this.closed = true;
      }
      CountDownLatch done = new CountDownLatch(1);
      try {
         this.loop.execute(() -> {
            try {
               this.dropSocket(true);
               this.buffer.flush();
               this.config.saveIfChanged();
            } finally {
               done.countDown();
            }
         });
         done.await(Math.max(0L, waitMillis), TimeUnit.MILLISECONDS);
      } catch (RejectedExecutionException e) {
         // Closed twice at the same moment; nothing left to do.
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
      }
      this.loop.shutdown();
      this.uploader.shutdownNow();
      this.workers.shutdownNow();
      this.disk.shutdown();
      try {
         this.http.shutdownNow();
      } catch (RuntimeException e) {
         // Nothing to do: the threads are daemons.
      }
      this.httpThreads.shutdown();
   }

   /** Switches the online integration on or off (the settings screen). Saved by the link's thread. */
   public void setEnabled(boolean enabled) {
      this.config.setEnabled(enabled);
      this.run(this::saveConfig);
   }

   /**
    * Sets the backend's address (the settings screen). Returns null when it was taken, else what
    * is wrong with it in plain words. While the device is paired the address cannot be changed:
    * the token belongs to the backend it came from and must not be sent anywhere else.
    */
   public String setBackendUrl(String raw) {
      String normalized;
      try {
         normalized = CloudConfig.normalizeUrl(raw);
      } catch (IllegalArgumentException e) {
         return e.getMessage();
      }
      if (!normalized.equals(this.config.backendUrl())) {
         if (this.config.paired() || this.unpairing || this.pairing.get()) {
            return "Unpair this device before changing the address.";
         }
         this.config.setBackendUrl(normalized);
         this.run(() -> {
            this.dropSocket(true);
            this.attempt = 0;
            this.retryAtMono = 0L;
            this.saveConfig();
         });
      }
      return null;
   }

   // ---------------------------------------------------------------- For the game thread

   /** The link's status right now. */
   public Status status() {
      return this.status;
   }

   /** The config this link works with (its getters are safe from any thread). */
   public CloudConfig config() {
      return this.config;
   }

   /** The event buffer this link sends from. */
   public EventBuffer buffer() {
      return this.buffer;
   }

   /** The settings the backend sent last (kept in the config, so they hold while offline). */
   public CloudSettings settings() {
      return this.config.settings();
   }

   /**
    * The settings, once after every change (and once after startup); null when nothing changed
    * since the last call. For one polling thread (the game thread).
    */
   public CloudSettings pollSettingsChange() {
      int version = this.settingsVersion.get();
      return this.settingsSeen.getAndSet(version) == version ? null : this.config.settings();
   }

   /**
    * Changes settings on the mod's side, for a dashboard command the backend also stores (such as
    * "set_auto_screenshots"): merged like a settings frame from the backend, saved, kept while
    * offline, and offered once by {@link #pollSettingsChange}. The backend's next settings frame
    * wins. Any thread; the file is written on the link's thread.
    */
   public void applySettings(JsonObject partial) {
      if (partial == null) {
         return;
      }
      if (this.config.mergeSettings(partial.deepCopy())) {
         this.settingsVersion.incrementAndGet();
      }
      this.run(this.config::saveIfChanged);
   }

   /**
    * Hands over the current state snapshot (PROTOCOL.md section 3). Only the latest one is kept.
    * The link sends it when it differs from the one sent last, at most once a second, and again
    * every 5 s. The object is turned into text here, so the caller may reuse it afterwards.
    */
   public void publishState(JsonObject state) {
      if (state == null) {
         return;
      }
      try {
         this.latestState.set(Json.text(state));
      } catch (RuntimeException e) {
         // A number that JSON cannot carry (NaN): keep the previous snapshot.
      }
   }

   /**
    * Queues an event ("sample", "session", "activity", "chat") with the time now; see
    * {@link #event(String, long, JsonObject)}.
    */
   public long event(String type, JsonObject data) {
      return this.event(type, System.currentTimeMillis(), data);
   }

   /**
    * Queues an event that happened at {@code ts}. Returns its seq, or 0 when it was not taken:
    * the integration is switched off or not paired (nothing is collected then), or the event is
    * not valid or too large. The event is kept until the backend acknowledges it.
    */
   public long event(String type, long ts, JsonObject data) {
      try {
         if (!this.config.enabled() || !this.config.paired()) {
            return 0L;
         }
         return this.buffer.add(type, ts, data);
      } catch (RuntimeException e) {
         return 0L;
      }
   }

   /**
    * The next remote command to run, or null. The link has checked it already: it is new (replay
    * protection), not expired, of a known type, its chat or command text is valid and within the
    * rate limit, and no other command is running (only "stop" comes through while one is). The
    * backend was told "received". The caller runs it on the game thread and must answer with
    * {@link #commandExecuting}, then {@link #commandCompleted} or {@link #commandFailed}; when a
    * "stop" ends a running command, answer for that one too.
    */
   public RemoteCommand pollCommand() {
      return this.commands.poll();
   }

   /** Tells the backend the command is being carried out. */
   public void commandExecuting(String id, String message) {
      this.report(id, "executing", message);
   }

   /** Tells the backend the command is done, with a message a person can read ("Sold 21 fish."). */
   public void commandCompleted(String id, String message) {
      this.report(id, "completed", message);
   }

   /** Tells the backend the command failed, with the reason in plain words. */
   public void commandFailed(String id, String message) {
      this.report(id, "failed", message);
   }

   /** The backend's time now (ms since the epoch), from the difference learned at welcome and pong. */
   public long serverTimeMillis() {
      return System.currentTimeMillis() + this.clockOffset;
   }

   /**
    * An executor that runs tasks one after the other on a daemon thread of the link. Meant for
    * small disk writes that must stay off the game thread, like {@link ProfitTracker}'s saves.
    */
   public Executor diskExecutor() {
      return this.disk;
   }

   // ---------------------------------------------------------------- Pairing

   /**
    * Pairs this installation with the dashboard, using the code the dashboard shows. The answer
    * arrives through the future, completed on a thread of the link: look at it from the game
    * thread with {@code isDone()}, do not run game code in a callback. On success the token is
    * stored, the integration is switched on and the link connects. Never completes exceptionally.
    */
   public CompletableFuture<Result> pair(String code, String deviceName) {
      CompletableFuture<Result> future = new CompletableFuture<>();
      String normalizedCode = normalizeCode(code);
      if (normalizedCode == null) {
         future.complete(new Result(false, "A pairing code has 8 letters and digits, like K7QM-2XPD."));
         return future;
      }
      String url = this.config.backendUrl();
      String problem = CloudConfig.urlProblem(url);
      if (problem != null) {
         future.complete(new Result(false, problem));
         return future;
      }
      if (this.config.paired()) {
         future.complete(new Result(false, "This device is paired already. Unpair it first."));
         return future;
      }
      if (this.closed || !this.pairing.compareAndSet(false, true)) {
         future.complete(new Result(false, this.closed ? "The mod is shutting down." : "Pairing is under way already."));
         return future;
      }
      String name = CloudConfig.cleanName(deviceName);
      String sentName = name == null ? "Minecraft" : name;
      try {
         this.workers.execute(() -> {
            Result failure;
            try {
               failure = this.requestPairing(url, normalizedCode, sentName, future);
            } catch (InterruptedException e) {
               Thread.currentThread().interrupt();
               failure = new Result(false, "Pairing was interrupted.");
            } catch (Exception e) {
               CloudLog.warn("Pairing failed: " + CloudLog.describe(e));
               failure = new Result(false, plainWords(e));
            }
            if (failure != null) {
               // Free the flag first: whoever sees the answer may try again at once.
               this.pairing.set(false);
               future.complete(failure);
            }
         });
      } catch (RejectedExecutionException e) {
         this.pairing.set(false);
         future.complete(new Result(false, "The mod is busy. Try again."));
      }
      return future;
   }

   /**
    * Asks the backend to pair, on a worker thread. Returns what went wrong, or null when the
    * backend agreed and the rest (storing the token, completing the future) was handed to the
    * link's thread.
    */
   private Result requestPairing(String url, String code, String name, CompletableFuture<Result> future) throws Exception {
      JsonObject body = new JsonObject();
      body.addProperty("code", code);
      body.addProperty("name", name);
      body.addProperty("modVersion", this.modVersion);
      HttpRequest request = HttpRequest.newBuilder(CloudConfig.httpUri(CloudConfig.normalizeUrl(url), "/api/device/pair"))
         .timeout(Duration.ofMillis(this.timing.httpTimeoutMs))
         .header("Content-Type", "application/json")
         .POST(HttpRequest.BodyPublishers.ofString(Json.text(body), StandardCharsets.UTF_8))
         .build();
      HttpResponse<String> response = this.http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      JsonObject answer = Json.object(response.body());
      if (response.statusCode() != 200) {
         return new Result(false, pairError(response.statusCode(), answer));
      }
      String deviceId = Json.string(answer, "deviceId");
      String token = Json.string(answer, "token");
      String givenName = Json.string(answer, "name");
      if (deviceId == null || deviceId.isBlank() || !CloudConfig.usableToken(token)) {
         return new Result(false, "The backend's answer could not be understood.");
      }
      String finalName = givenName == null || givenName.isBlank() ? name : givenName;
      boolean handedOver = this.run(() -> {
         Result result = new Result(false, "The pairing could not be stored.");
         try {
            this.dropSocket(false);
            this.config.setPairing(deviceId, token, finalName);
            this.config.setEnabled(true);
            this.seenCommands.clear();
            this.unfinished.clear();
            this.commands.clear();
            this.attempt = 0;
            this.retryAtMono = 0L;
            this.saveConfig();
            CloudLog.info("Paired with the backend as \"" + this.config.deviceName() + "\".");
            result = new Result(true, "Paired as \"" + this.config.deviceName() + "\".");
         } finally {
            this.pairing.set(false);
            future.complete(result);
         }
      });
      return handedOver ? null : new Result(false, "The mod is shutting down.");
   }

   /**
    * Ends the pairing: asks the backend to revoke this device's token and forgets it here, also
    * when the backend cannot be reached (the message then says so). Buffered events are dropped.
    * The future is completed on a thread of the link and never exceptionally.
    */
   public CompletableFuture<Result> unpair() {
      CompletableFuture<Result> future = new CompletableFuture<>();
      String token = this.config.token();
      String url = this.config.backendUrl();
      if (token == null) {
         future.complete(new Result(true, "This device is not paired."));
         return future;
      }
      this.unpairing = true;
      this.run(() -> this.dropSocket(true));
      Runnable job = () -> {
         String trouble = null;
         try {
            HttpRequest request = HttpRequest.newBuilder(CloudConfig.httpUri(CloudConfig.normalizeUrl(url), "/api/device/unpair"))
               .timeout(Duration.ofMillis(this.timing.httpTimeoutMs))
               .header("Authorization", "Bearer " + token)
               .POST(HttpRequest.BodyPublishers.noBody())
               .build();
            HttpResponse<String> response = this.http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200 && response.statusCode() != 401) {
               trouble = "The backend answered HTTP " + response.statusCode() + ".";
            }
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            trouble = "The request was interrupted.";
         } catch (Exception e) {
            trouble = plainWords(e);
         }
         String finalTrouble = trouble;
         Runnable forget = () -> {
            try {
               this.config.forgetToken(false);
               this.buffer.clear();
               this.commands.clear();
               this.unfinished.clear();
               this.seenCommands.clear();
               this.saveConfig();
               CloudLog.info("Unpaired from the backend.");
            } finally {
               this.unpairing = false;
               future.complete(new Result(true, finalTrouble == null
                  ? "Unpaired."
                  : "Unpaired on this computer, but the backend could not be told (" + finalTrouble + ") Remove the device in the dashboard too."));
            }
         };
         if (!this.run(forget)) {
            this.unpairing = false;
            future.complete(new Result(false, "The mod is shutting down."));
         }
      };
      try {
         this.workers.execute(job);
      } catch (RejectedExecutionException e) {
         this.unpairing = false;
         future.complete(new Result(false, "The mod is busy. Try again."));
      }
      return future;
   }

   /** A typed pairing code as "XXXX-XXXX", or null when it is not one. Spaces, dashes and letter case do not matter. */
   static String normalizeCode(String raw) {
      if (raw == null) {
         return null;
      }
      StringBuilder code = new StringBuilder();
      for (char c : raw.toUpperCase(Locale.ROOT).toCharArray()) {
         if (c == '-' || Character.isWhitespace(c)) {
            continue;
         }
         if (CODE_ALPHABET.indexOf(c) < 0) {
            return null;
         }
         code.append(c);
      }
      return code.length() == 8 ? code.substring(0, 4) + "-" + code.substring(4) : null;
   }

   private static String pairError(int statusCode, JsonObject answer) {
      String error = Amounts.clean(Json.string(answer, "error"));
      if (!error.isEmpty()) {
         return error.length() > 200 ? error.substring(0, 200) : error;
      }
      return switch (statusCode) {
         case 400, 404 -> "That pairing code is not valid or has expired.";
         case 429 -> "Too many attempts. Try again later.";
         default -> "The backend refused the pairing (HTTP " + statusCode + ").";
      };
   }

   // ---------------------------------------------------------------- Screenshots

   /**
    * Encodes a screenshot and uploads it (PROTOCOL.md section 7), all off the calling thread:
    * scaled to at most 1280 pixels wide, JPEG at quality 0.8, up to three attempts with a pause
    * between them. The pixel array must not be changed afterwards.
    *
    * @param rgb one 0xRRGGBB int per pixel, row by row from the top
    * @param meta the metadata without "width" and "height" (the link adds those after scaling):
    *    "takenAt", "reason", "commandId", "status", "island", "sessionSec", "money", "tokens"
    * @return the outcome, completed on a thread of the link, never exceptionally
    */
   public CompletableFuture<ScreenshotResult> uploadScreenshot(int[] rgb, int width, int height, JsonObject meta) {
      CompletableFuture<ScreenshotResult> future = new CompletableFuture<>();
      String token = this.config.token();
      String url = this.config.backendUrl();
      if (this.closed || !this.started || !this.config.enabled() || token == null || CloudConfig.urlProblem(url) != null) {
         // Also after the settings screen's Disconnect: nothing goes to the backend then.
         future.complete(new ScreenshotResult(false, null, "The website connection is not set up."));
         return future;
      }
      JsonObject metaCopy;
      try {
         metaCopy = meta == null ? new JsonObject() : meta.deepCopy();
      } catch (RuntimeException e) {
         future.complete(new ScreenshotResult(false, null, "The screenshot's details could not be read."));
         return future;
      }
      if (this.waitingUploads.incrementAndGet() > MAX_WAITING_UPLOADS) {
         this.waitingUploads.decrementAndGet();
         future.complete(new ScreenshotResult(false, null, "Earlier screenshots are still being uploaded."));
         return future;
      }
      try {
         this.uploader.execute(() -> {
            ScreenshotResult result;
            try {
               result = this.upload(rgb, width, height, metaCopy, token, url);
            } catch (Throwable e) {
               CloudLog.warn("A screenshot could not be uploaded: " + CloudLog.describe(e));
               result = new ScreenshotResult(false, null, "The screenshot could not be prepared.");
            }
            // Free the slot first: whoever sees the answer may upload again at once.
            this.waitingUploads.decrementAndGet();
            future.complete(result);
         });
      } catch (RejectedExecutionException e) {
         this.waitingUploads.decrementAndGet();
         future.complete(new ScreenshotResult(false, null, "The mod is shutting down."));
      }
      return future;
   }

   /** Runs on the upload thread. */
   private ScreenshotResult upload(int[] rgb, int width, int height, JsonObject meta, String token, String url) throws Exception {
      ScreenshotEncoder.Picture picture = ScreenshotEncoder.encode(rgb, width, height);
      meta.addProperty("width", picture.width());
      meta.addProperty("height", picture.height());
      String id = UUID.randomUUID().toString();
      String metaHeader = Base64.getUrlEncoder().withoutPadding().encodeToString(Json.text(meta).getBytes(StandardCharsets.UTF_8));
      URI uri = CloudConfig.httpUri(CloudConfig.normalizeUrl(url), "/api/device/screenshots");
      String problem = "The backend cannot be reached.";
      for (int tries = 1; tries <= UPLOAD_ATTEMPTS; tries++) {
         if (tries > 1) {
            long[] waits = this.timing.uploadBackoffMs;
            Thread.sleep(waits[Math.min(tries - 2, waits.length - 1)]);
         }
         try {
            HttpRequest request = HttpRequest.newBuilder(uri)
               .timeout(Duration.ofMillis(this.timing.uploadTimeoutMs))
               .header("Authorization", "Bearer " + token)
               .header("Content-Type", picture.contentType())
               .header("X-Screenshot-Id", id)
               .header("X-Screenshot-Meta", metaHeader)
               .POST(HttpRequest.BodyPublishers.ofByteArray(picture.bytes()))
               .build();
            HttpResponse<String> response = this.http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code == 200) {
               String stored = Json.string(Json.object(response.body()), "id");
               return new ScreenshotResult(true, stored == null || stored.isBlank() ? id : stored, "Screenshot uploaded.");
            }
            if (code == 401) {
               this.run(() -> {
                  if (token.equals(this.config.token())) {
                     this.revoked();
                  }
               });
               return new ScreenshotResult(false, id, "The backend no longer accepts this device.");
            }
            if (code == 400 || code == 413) {
               return new ScreenshotResult(false, id, code == 413 ? "The backend found the screenshot too large." : "The backend refused the screenshot.");
            }
            problem = "The backend answered HTTP " + code + ".";
         } catch (InterruptedException e) {
            throw e;
         } catch (Exception e) {
            problem = plainWords(e);
         }
      }
      return new ScreenshotResult(false, id, "The upload failed after " + UPLOAD_ATTEMPTS + " attempts. " + problem);
   }

   // ---------------------------------------------------------------- The link's thread

   /** Runs a task on the link's thread. False when the link is closed. */
   private boolean run(Runnable task) {
      try {
         this.loop.execute(() -> {
            try {
               task.run();
            } catch (Throwable e) {
               CloudLog.warn("The cloud link hit a problem: " + CloudLog.describe(e));
            }
         });
         return true;
      } catch (RejectedExecutionException e) {
         return false;
      }
   }

   private static long mono() {
      return System.nanoTime() / 1_000_000L;
   }

   private void saveConfig() {
      this.config.save();
   }

   private void tick() {
      try {
         long now = mono();
         this.config.saveIfChanged();
         if (this.buffer.needsFlush() && now - this.lastFlushMono >= this.timing.flushEveryMs) {
            this.lastFlushMono = now;
            this.buffer.flush();
         }
         if (!this.wanted()) {
            if (this.socket != null || this.phase != Phase.IDLE) {
               this.dropSocket(true);
            }
            this.attempt = 0;
            this.retryAtMono = 0L;
            return;
         }
         switch (this.phase) {
            case IDLE -> {
               if (now >= this.retryAtMono) {
                  this.connect(now);
               }
            }
            case CONNECTING -> {
               if (now - this.connectStartedMono > this.timing.connectTimeoutMs + 5_000L) {
                  this.lost("The backend did not answer in time.", null);
               }
            }
            case OPEN, READY -> {
               if (now - this.lastReceivedMono > this.timing.receiveTimeoutMs) {
                  this.lost("The backend stopped answering.", null);
                  return;
               }
               if (this.phase == Phase.READY) {
                  this.sendStateIfDue(now);
                  this.sendEventsIfDue(now);
                  this.forgetStaleCommands(now);
               }
               // The protocol's ping: after 10 s without sending. Two more, which it allows: after 10 s
               // without receiving (so a quiet but healthy backend is not taken for a dead one), and once
               // a minute (so the difference to the backend's clock stays known).
               boolean quiet = this.out.isEmpty() && !this.sending;
               boolean sentNothing = now - this.lastSentMono >= this.timing.pingIdleMs;
               boolean heardNothing = now - this.lastReceivedMono >= this.timing.pingIdleMs && now - this.lastPingMono >= this.timing.pingIdleMs;
               if (quiet && (sentNothing || heardNothing || now - this.lastPingMono >= this.timing.clockPingMs)) {
                  this.lastPingMono = now;
                  this.lastPingTs = System.currentTimeMillis();
                  this.send("{\"t\":\"ping\",\"ts\":" + this.lastPingTs + "}");
               }
            }
         }
         this.tickProblem = null;
      } catch (Throwable e) {
         String problem = CloudLog.describe(e);
         if (!problem.equals(this.tickProblem)) {
            this.tickProblem = problem;
            CloudLog.warn("The cloud link hit a problem: " + problem);
         }
      }
   }

   /** Whether the link should be connected now. When not, the status says why. */
   private boolean wanted() {
      if (!this.started || !this.config.enabled()) {
         this.setStatus(State.DISABLED, 0L, null);
         return false;
      }
      if (this.unpairing) {
         this.setStatus(State.NOT_PAIRED, 0L, null);
         return false;
      }
      if (!this.config.paired()) {
         if (this.config.revoked()) {
            this.setStatus(State.REVOKED, 0L, "The backend no longer accepts this device. Pair it again.");
         } else {
            this.setStatus(State.NOT_PAIRED, 0L, null);
         }
         return false;
      }
      String problem = CloudConfig.urlProblem(this.config.backendUrl());
      if (problem != null) {
         this.setStatus(State.NOT_PAIRED, 0L, problem);
         return false;
      }
      return true;
   }

   private void setStatus(State state, long retryAt, String error) {
      Status current = this.status;
      if (current.state == state && current.retryAt == retryAt && java.util.Objects.equals(current.lastError, error)) {
         return;
      }
      long since = current.state == state ? current.since : System.currentTimeMillis();
      this.status = new Status(state, since, retryAt, error);
   }

   private void connect(long now) {
      String token = this.config.token();
      URI uri = CloudConfig.webSocketUri(CloudConfig.normalizeUrl(this.config.backendUrl()));
      this.phase = Phase.CONNECTING;
      this.connectStartedMono = now;
      int g = ++this.generation;
      this.setStatus(State.CONNECTING, 0L, this.status.lastError);
      try {
         this.http.newWebSocketBuilder()
            .header("Authorization", "Bearer " + token)
            .connectTimeout(Duration.ofMillis(this.timing.connectTimeoutMs))
            .buildAsync(uri, new SocketListener(g))
            .whenComplete((ws, error) -> this.run(() -> {
               if (g != this.generation) {
                  if (ws != null) {
                     ws.abort();
                  }
               } else if (error != null) {
                  this.connectFailed(error);
               }
            }));
      } catch (RuntimeException e) {
         this.connectFailed(e);
      }
   }

   private void connectFailed(Throwable error) {
      Throwable cause = rootCause(error);
      if (cause instanceof WebSocketHandshakeException handshake && handshake.getResponse() != null && handshake.getResponse().statusCode() == 401) {
         this.revoked();
         return;
      }
      this.lost(plainWords(error), CloudLog.describe(cause));
   }

   /** Receives the socket's callbacks on the HTTP client's threads and passes them to the link's thread. */
   private final class SocketListener implements WebSocket.Listener {
      private final int g;
      private final StringBuilder text = new StringBuilder();

      SocketListener(int g) {
         this.g = g;
      }

      @Override
      public void onOpen(WebSocket ws) {
         CloudLink.this.run(() -> CloudLink.this.opened(this.g, ws));
         ws.request(1L);
      }

      @Override
      public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
         this.text.append(data);
         if (this.text.length() > MAX_MESSAGE_CHARS) {
            this.text.setLength(0);
            CloudLink.this.run(() -> {
               if (this.g == CloudLink.this.generation) {
                  CloudLink.this.lost("The backend sent a message that is too large.", null);
               }
            });
            return null;
         }
         if (last) {
            String message = this.text.toString();
            this.text.setLength(0);
            CloudLink.this.run(() -> CloudLink.this.received(this.g, message));
         }
         ws.request(1L);
         return null;
      }

      @Override
      public CompletionStage<?> onPing(WebSocket ws, java.nio.ByteBuffer message) {
         CloudLink.this.run(() -> CloudLink.this.heard(this.g));
         ws.request(1L);
         return null;
      }

      @Override
      public CompletionStage<?> onPong(WebSocket ws, java.nio.ByteBuffer message) {
         CloudLink.this.run(() -> CloudLink.this.heard(this.g));
         ws.request(1L);
         return null;
      }

      @Override
      public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
         CloudLink.this.run(() -> CloudLink.this.closedByBackend(this.g, code));
         return null;
      }

      @Override
      public void onError(WebSocket ws, Throwable error) {
         CloudLink.this.run(() -> {
            if (this.g == CloudLink.this.generation) {
               CloudLink.this.lost("The connection to the backend was lost.", CloudLog.describe(rootCause(error)));
            }
         });
      }
   }

   /** A WebSocket-level ping or pong arrived: the other side is alive. */
   private void heard(int g) {
      if (g == this.generation) {
         this.lastReceivedMono = mono();
      }
   }

   private void opened(int g, WebSocket ws) {
      if (g != this.generation || this.phase != Phase.CONNECTING) {
         ws.abort();
         return;
      }
      long now = mono();
      this.socket = ws;
      this.phase = Phase.OPEN;
      this.openedAtMono = now;
      this.lastReceivedMono = now;
      this.lastSentMono = now;
      this.lastPingMono = now;
      this.out.clear();
      this.sending = false;
      this.inFlightLastSeq = 0L;
      this.highestSentSeq = 0L;
      JsonObject hello = new JsonObject();
      hello.addProperty("t", "hello");
      hello.addProperty("protocol", PROTOCOL);
      hello.addProperty("modVersion", this.modVersion);
      hello.addProperty("installId", this.buffer.installId());
      hello.addProperty("trackerId", this.trackerId);
      hello.addProperty("lastCommandSeq", this.config.commandSeq());
      hello.addProperty("buffered", this.buffer.size());
      this.send(Json.text(hello));
   }

   private void closedByBackend(int g, int code) {
      if (g != this.generation) {
         return;
      }
      if (code == CLOSE_REVOKED) {
         this.revoked();
         return;
      }
      String problem = switch (code) {
         case CLOSE_REPLACED -> "This device connected to the backend from somewhere else.";
         case 1006 -> "The connection to the backend was lost.";
         case 1001, 1012, 1013 -> "The backend is restarting.";
         default -> "The backend closed the connection (code " + code + ").";
      };
      this.lost(problem, "close code " + code);
   }

   /** The token is unknown to the backend or was revoked: forget it and stop trying. */
   private void revoked() {
      CloudLog.warn("The backend no longer accepts this device. The token was forgotten; pair the device again.");
      this.dropSocket(false);
      this.config.forgetToken(true);
      this.buffer.clear();
      this.commands.clear();
      this.unfinished.clear();
      this.seenCommands.clear();
      this.saveConfig();
      this.attempt = 0;
      this.retryAtMono = 0L;
      this.setStatus(State.REVOKED, 0L, "The backend no longer accepts this device. Pair it again.");
   }

   /**
    * The connection is gone or could not be made: plan the next attempt. The problem is logged
    * when it is a new one, not at every attempt, so a long outage does not fill the log.
    */
   private void lost(String problem, String detail) {
      if (!problem.equals(this.loggedProblem)) {
         this.loggedProblem = problem;
         CloudLog.info("Offline: " + problem + (detail == null ? "" : " (" + detail + ")") + " Trying again by itself.");
      }
      long now = mono();
      boolean wasUp = this.phase == Phase.OPEN || this.phase == Phase.READY;
      if (wasUp && now - this.openedAtMono >= this.timing.stableMs) {
         this.attempt = 0;
      }
      if (this.inFlightLastSeq != 0L) {
         this.frameNotAcknowledged();
      }
      this.dropSocket(false);
      long delay = backoffMillis(this.attempt, ThreadLocalRandom.current().nextDouble(), this.timing.backoffBaseMs, this.timing.backoffCapMs);
      this.attempt = Math.min(this.attempt + 1, 30);
      this.retryAtMono = now + delay;
      this.setStatus(State.OFFLINE, System.currentTimeMillis() + delay, problem);
   }

   /**
    * The wait before reconnect attempt number {@code attempt} (0 for the first), with the
    * protocol's numbers: 1 s doubling up to 60 s, times a jitter factor between 0.75 and 1.25.
    *
    * @param unit a random number from 0 to 1 that picks the jitter
    */
   public static long backoffMillis(int attempt, double unit) {
      return backoffMillis(attempt, unit, BACKOFF_BASE_MS, BACKOFF_CAP_MS);
   }

   static long backoffMillis(int attempt, double unit, long baseMs, long capMs) {
      long plain = attempt >= 30 ? capMs : Math.min(capMs, baseMs << Math.max(0, attempt));
      double factor = 1.0 - BACKOFF_JITTER + 2.0 * BACKOFF_JITTER * Math.max(0.0, Math.min(1.0, unit));
      return Math.round(plain * factor);
   }

   /** Lets go of the socket. Politely (a close frame first) when the mod itself ends the connection. */
   private void dropSocket(boolean polite) {
      WebSocket ws = this.socket;
      this.socket = null;
      this.generation++;
      this.phase = Phase.IDLE;
      this.out.clear();
      this.sending = false;
      this.inFlightLastSeq = 0L;
      if (ws == null) {
         return;
      }
      if (polite) {
         try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "").whenComplete((w, e) -> {
               try {
                  this.loop.schedule(ws::abort, 500L, TimeUnit.MILLISECONDS);
               } catch (RejectedExecutionException closedAlready) {
                  ws.abort();
               }
            });
            return;
         } catch (RuntimeException e) {
            // Fall through to the abrupt way.
         }
      }
      ws.abort();
   }

   private void send(String frame) {
      this.out.add(frame);
      this.drain();
   }

   /** Sends the queued frames one after the other; the JDK's socket takes one at a time. */
   private void drain() {
      WebSocket ws = this.socket;
      if (ws == null || this.sending || this.out.isEmpty()) {
         return;
      }
      String frame = this.out.poll();
      this.sending = true;
      this.lastSentMono = mono();
      int g = this.generation;
      CompletableFuture<WebSocket> sent;
      try {
         sent = ws.sendText(frame, true);
      } catch (RuntimeException e) {
         sent = CompletableFuture.failedFuture(e);
      }
      sent.whenComplete((w, error) -> this.run(() -> {
         if (g != this.generation) {
            return;
         }
         this.sending = false;
         if (error != null) {
            this.lost("The connection to the backend was lost.", CloudLog.describe(rootCause(error)));
         } else {
            this.drain();
         }
      }));
   }

   private void received(int g, String message) {
      if (g != this.generation) {
         return;
      }
      long now = mono();
      this.lastReceivedMono = now;
      JsonObject json = Json.object(message);
      String type = Json.string(json, "t");
      if (type == null) {
         CloudLog.info("The backend sent a message that is not understood; ignored.");
         return;
      }
      switch (type) {
         case "welcome" -> this.onWelcome(json, now);
         case "settings" -> this.onSettings(Json.child(json, "settings"));
         case "cmd" -> this.onCommand(json, now);
         case "ack" -> this.onAck(json, now);
         case "ping" -> {
            long ts = Json.number(json, "ts", 0L);
            this.send("{\"t\":\"pong\",\"ts\":" + ts + ",\"now\":" + System.currentTimeMillis() + "}");
         }
         case "pong" -> this.onPong(json);
         default -> {
            if (this.unknownTypes.size() < 20 && this.unknownTypes.add(type)) {
               String shown = Amounts.clean(type);
               CloudLog.info("The backend sent a message of an unknown kind (\"" + (shown.length() > 40 ? shown.substring(0, 40) : shown) + "\"); ignored.");
            }
         }
      }
   }

   private void onWelcome(JsonObject json, long now) {
      long serverTime = Json.number(json, "serverTime", 0L);
      if (serverTime > 0L) {
         this.clockOffset = serverTime - System.currentTimeMillis();
      }
      this.config.setDevice(Json.string(json, "deviceId"), Json.string(json, "deviceName"));
      this.onSettings(Json.child(json, "settings"));
      this.config.saveIfChanged();
      if (this.phase == Phase.OPEN) {
         this.phase = Phase.READY;
         this.lastStateSent = null;
         this.lastStateMono = now - this.timing.stateMaxMs;
         this.setStatus(State.CONNECTED, 0L, null);
         this.loggedProblem = null;
         CloudLog.info("Connected to the backend.");
         this.sendStateIfDue(now);
         this.sendEventsIfDue(now);
      }
   }

   private void onSettings(JsonObject settings) {
      if (settings != null && this.config.mergeSettings(settings)) {
         this.settingsVersion.incrementAndGet();
      }
      this.config.saveIfChanged();
   }

   private void onPong(JsonObject json) {
      long local = System.currentTimeMillis();
      long ts = Json.number(json, "ts", 0L);
      long theirs = Json.number(json, "now", 0L);
      if (theirs <= 0L || ts != this.lastPingTs) {
         return;
      }
      long roundTrip = local - ts;
      if (roundTrip >= 0L && roundTrip < 10_000L) {
         this.clockOffset = theirs + roundTrip / 2L - local;
      }
   }

   private void sendStateIfDue(long now) {
      String state = this.latestState.get();
      if (state == null || this.out.size() >= MAX_QUEUED_FRAMES) {
         return;
      }
      long since = now - this.lastStateMono;
      boolean changed = !state.equals(this.lastStateSent);
      if (changed && since >= this.timing.stateMinMs || since >= this.timing.stateMaxMs) {
         this.lastStateSent = state;
         this.lastStateMono = now;
         this.send("{\"t\":\"state\",\"ts\":" + System.currentTimeMillis() + ",\"state\":" + state + "}");
      }
   }

   /** Sends the oldest unacknowledged events, one frame at a time: the next goes out when the last was acknowledged. */
   private void sendEventsIfDue(long now) {
      if (this.inFlightLastSeq != 0L) {
         if (now - this.inFlightMono < this.timing.ackTimeoutMs) {
            return;
         }
         // No acknowledgement for a long time: send again. The backend stores an event only once.
         this.inFlightLastSeq = 0L;
      }
      if (this.out.size() >= MAX_QUEUED_FRAMES) {
         return;
      }
      List<EventBuffer.Event> batch = this.buffer.peek(this.frameLimit, EventBuffer.MAX_FRAME_BYTES);
      if (batch.isEmpty()) {
         return;
      }
      StringBuilder frame = new StringBuilder("{\"t\":\"events\",\"events\":[");
      for (int i = 0; i < batch.size(); i++) {
         if (i > 0) {
            frame.append(',');
         }
         frame.append(batch.get(i).json());
      }
      frame.append("]}");
      this.inFlightFirstSeq = batch.get(0).seq();
      this.inFlightLastSeq = batch.get(batch.size() - 1).seq();
      this.inFlightMono = now;
      this.highestSentSeq = Math.max(this.highestSentSeq, this.inFlightLastSeq);
      this.send(frame.toString());
   }

   private void onAck(JsonObject json, long now) {
      long seq = Json.number(json, "seq", 0L);
      // Only what was sent on this connection can be acknowledged.
      long upTo = Math.min(seq, this.highestSentSeq);
      if (upTo <= 0L) {
         return;
      }
      this.buffer.ack(upTo);
      if (this.inFlightLastSeq != 0L && seq >= this.inFlightLastSeq) {
         this.inFlightLastSeq = 0L;
         this.frameLimit = Math.min(EventBuffer.MAX_FRAME_EVENTS, this.frameLimit * 2);
         this.stuckSeq = 0L;
         this.stuckCount = 0;
         if (this.phase == Phase.READY) {
            this.sendEventsIfDue(now);
         }
      }
   }

   /**
    * The connection ended while a frame of events waited for its acknowledgement. Should the
    * frame itself be what breaks the connection, sending it whole again would never end: the next
    * frames are smaller, and an event that fails three times on its own is given up.
    */
   private void frameNotAcknowledged() {
      long first = this.inFlightFirstSeq;
      this.inFlightLastSeq = 0L;
      if (this.frameLimit > 1) {
         this.frameLimit = Math.max(1, this.frameLimit / 2);
         return;
      }
      if (this.stuckSeq == first) {
         this.stuckCount++;
      } else {
         this.stuckSeq = first;
         this.stuckCount = 1;
      }
      if (this.stuckCount >= 3) {
         this.buffer.drop(first);
         this.stuckSeq = 0L;
         this.stuckCount = 0;
         CloudLog.warn("Event " + first + " could not be delivered in three connections and was dropped.");
      }
   }

   // ---------------------------------------------------------------- Commands

   private void onCommand(JsonObject json, long now) {
      String id = Json.string(json, "id");
      if (id == null || id.isBlank() || id.length() > 100) {
         CloudLog.info("The backend sent a command without an id; ignored.");
         return;
      }
      // Replay protection: a known id, a number that is not newer, or a command past its time is refused.
      if (this.seenCommands.contains(id)) {
         this.sendCommandStatus(id, "failed", "Refused: this command was received before.");
         return;
      }
      this.seenCommands.add(id);
      if (this.seenCommands.size() > MAX_SEEN_COMMANDS) {
         Iterator<String> oldest = this.seenCommands.iterator();
         oldest.next();
         oldest.remove();
      }
      long seq = Json.number(json, "seq", -1L);
      if (seq <= this.config.commandSeq()) {
         this.sendCommandStatus(id, "failed", "Refused: the command is not newer than the last one accepted.");
         return;
      }
      long expiresAt = Json.number(json, "expiresAt", -1L);
      if (expiresAt <= 0L || this.serverTimeMillis() > expiresAt) {
         this.sendCommandStatus(id, "failed", "Refused: the command had expired when it arrived.");
         return;
      }
      String type = Json.string(json, "type");
      if (type == null) {
         this.sendCommandStatus(id, "failed", "Refused: the command is incomplete.");
         return;
      }
      this.config.setCommandSeq(seq);
      this.saveConfig();
      if (!RemoteCommand.TYPES.contains(type)) {
         String shown = Amounts.clean(type);
         this.sendCommandStatus(id, "failed", "This version of the mod does not know the command \"" + (shown.length() > 40 ? shown.substring(0, 40) : shown) + "\".");
         return;
      }
      JsonObject args = Json.child(json, "args");
      RemoteCommand command = new RemoteCommand(id, seq, type, args == null ? new JsonObject() : args.deepCopy(), Json.number(json, "issuedAt", 0L), expiresAt);
      boolean text = RemoteCommand.CHAT.equals(type) || RemoteCommand.COMMAND.equals(type);
      if (text) {
         String problem = RemoteCommand.textProblem(type, command.text());
         if (problem != null) {
            this.sendCommandStatus(id, "failed", problem);
            return;
         }
      }
      if (!this.unfinished.isEmpty() && !RemoteCommand.STOP.equals(type) || this.commands.size() >= MAX_WAITING_COMMANDS) {
         this.sendCommandStatus(id, "failed", "Still busy with the previous command.");
         return;
      }
      if (text && !this.chatLimiter.tryAcquire(now)) {
         this.sendCommandStatus(id, "failed", "Too many messages in a short time. Wait a moment.");
         return;
      }
      this.unfinished.put(id, now);
      this.sendCommandStatus(id, "received", "");
      this.commands.add(command);
   }

   private void report(String id, String status, String message) {
      if (id == null) {
         return;
      }
      this.run(() -> {
         if (!status.equals("executing")) {
            this.unfinished.remove(id);
         }
         this.sendCommandStatus(id, status, message);
      });
   }

   /** Sends a command's status if the backend is there; a status for a lost connection is not kept (the backend failed the command already). */
   private void sendCommandStatus(String id, String status, String message) {
      if (this.socket == null || this.phase == Phase.IDLE || this.phase == Phase.CONNECTING) {
         return;
      }
      String text = message == null ? "" : message;
      JsonObject frame = new JsonObject();
      frame.addProperty("t", "cmd");
      frame.addProperty("id", id);
      frame.addProperty("status", status);
      frame.addProperty("message", text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text);
      frame.addProperty("ts", System.currentTimeMillis());
      this.send(Json.text(frame));
   }

   private void forgetStaleCommands(long now) {
      Iterator<Map.Entry<String, Long>> entries = this.unfinished.entrySet().iterator();
      while (entries.hasNext()) {
         if (now - entries.next().getValue() > this.timing.commandTimeoutMs) {
            entries.remove();
         }
      }
   }

   // ---------------------------------------------------------------- Words

   private static Throwable rootCause(Throwable error) {
      Throwable cause = error;
      for (int i = 0; i < 10 && cause != null && cause.getCause() != null
         && (cause instanceof java.util.concurrent.CompletionException || cause instanceof java.util.concurrent.ExecutionException); i++) {
         cause = cause.getCause();
      }
      return cause;
   }

   /** A network problem in words a person can read, without addresses or anything secret. */
   static String plainWords(Throwable error) {
      for (Throwable cause = rootCause(error); cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
         if (cause instanceof WebSocketHandshakeException handshake) {
            return handshake.getResponse() == null
               ? "The backend refused the connection."
               : "The backend refused the connection (HTTP " + handshake.getResponse().statusCode() + ").";
         }
         if (cause instanceof HttpTimeoutException) {
            return "The backend did not answer in time.";
         }
         if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
            return "The backend's address was not found.";
         }
         if (cause instanceof ConnectException) {
            return "The backend cannot be reached.";
         }
         if (cause instanceof SSLException) {
            return "The secure connection to the backend failed.";
         }
      }
      return "The connection to the backend failed.";
   }

   /** The link without anything secret: its status, the backend's address and how many events wait. */
   @Override
   public String toString() {
      Status s = this.status;
      return "CloudLink[" + s.state + (s.lastError == null ? "" : " (" + s.lastError + ")") + ", backend=" + this.config.backendUrl()
         + ", paired=" + this.config.paired() + ", buffered=" + this.buffer.size() + "]";
   }
}
