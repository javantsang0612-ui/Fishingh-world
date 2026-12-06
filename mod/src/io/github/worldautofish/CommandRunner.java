package io.github.worldautofish;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.github.worldautofish.cloud.CloudSettings;
import io.github.worldautofish.cloud.RemoteCommand;

/**
 * Runs the dashboard's commands (PROTOCOL.md section 4) on the client thread, through the mod's
 * own functions, and tells the backend how each went. One command at a time: a command that takes
 * time (start, resume, restart, sell, return to the spot, a screenshot) stays "executing" until
 * {@link #tick} sees it done, failed or timed out; "stop" is always taken and ends a running one.
 *
 * <p>No game classes here: the game is reached through {@link Host}, the backend through
 * {@link Reporter}, so the rules are tested outside the game. Client thread only.
 */
final class CommandRunner {
   /** How long a starting command may wait for autofishing to run (it may be waiting for a menu to close). */
   static final long START_TIMEOUT_MS = 30_000L;
   /** How long a sale or a walk back may take before the command gives up (the backend allows 5 minutes). */
   static final long LONG_TIMEOUT_MS = 280_000L;
   /** How long a screenshot may take to be captured and uploaded. */
   static final long SCREENSHOT_TIMEOUT_MS = 120_000L;

   /** What the runner needs from the game and the rest of the integration. Client thread. */
   interface Host {
      long now();

      boolean inWorld();

      /** AutoFishClient's phase name: "OFF", "FISH", "TO_VENDOR", ... */
      String phase();

      /** Off and about to start again by itself. */
      boolean retrying();

      boolean paused();

      /** On a selling trip, including the walk back (AutoFishClient's isSelling). */
      boolean selling();

      int fishCount();

      /** What the mod is doing, in words ("Using multipliers"). */
      String detail();

      /** The mod's last message, for the reason a command failed. */
      String lastMessage();

      /** Sales finished so far (a counter), and how many fish the last one sold. */
      long salesFinished();

      int lastSaleCount();

      /** Like the control page's Start: closes the pause menu, picks the rod from the hotbar, then F8. Takes effect later this tick. */
      void start();

      /** Forgets a {@link #start} or {@link #sell} that has not taken effect yet (they take effect in the routine's next tick). */
      void cancelQueued();

      /** Switches everything off now; the session ends with {@code endReason}. */
      void stop(String endReason);

      /** Stops fishing now but keeps the session open, paused. */
      void pause();

      /** Stops, then starts again from the island's landing (with /fishing), keeping the session. */
      void restart();

      /** Like the F9 key while fishing. Takes effect later this tick. */
      void sell();

      /** Cancels the trip under way and walks back to the fishing spot. Null when that began, else why it cannot. */
      String returnToSpot();

      /** Starts capturing a screenshot for this command. Null when it began, else why it cannot; the outcome comes through {@link #screenshotDone}. */
      String screenshot(String commandId);

      /** Ends the open session's statistics and starts new ones. Returns the message for the dashboard. */
      String resetSession();

      /** Switches automatic screenshots; returns the message for the dashboard. */
      String setAutoScreenshots(boolean enabled, Integer intervalSec);

      void sendChat(String text);

      void sendCommand(String text);
   }

   /** Where the answers go (the link). */
   interface Reporter {
      void executing(String id, String message);

      void completed(String id, String message);

      void failed(String id, String message);
   }

   private static final class Pending {
      final String id;
      final String type;
      final long since;
      final long salesAtStart;
      int ticks;
      boolean begun;

      Pending(String id, String type, long since, long salesAtStart) {
         this.id = id;
         this.type = type;
         this.since = since;
         this.salesAtStart = salesAtStart;
      }
   }

   private final Host host;
   private final Reporter out;
   private Pending pending;

   CommandRunner(Host host, Reporter out) {
      this.host = host;
      this.out = out;
   }

   /** Whether a command is still running. */
   boolean busy() {
      return this.pending != null;
   }

   /** The type of the command still running, or null. */
   String runningType() {
      return this.pending == null ? null : this.pending.type;
   }

   /** Takes a command the link handed over (already checked for replays, expiry and the rate limit). */
   void accept(RemoteCommand command) {
      if (command == null) {
         return;
      }
      String id = command.id();
      String type = command.type();
      if (this.pending != null && !RemoteCommand.STOP.equals(type)) {
         this.out.failed(id, "Still busy with the previous command.");
         return;
      }
      this.out.executing(id, null);
      try {
         this.run(id, type, command);
      } catch (RuntimeException e) {
         this.out.failed(id, "The mod could not carry this out: " + e.getClass().getSimpleName() + ".");
      }
   }

   private void run(String id, String type, RemoteCommand command) {
      boolean world = this.host.inWorld();
      String phase = this.host.phase();
      boolean running = CloudState.running(phase);
      boolean mining = "MINE_COAL".equals(phase);
      switch (type) {
         case RemoteCommand.STOP -> {
            if (this.pending != null) {
               this.out.failed(this.pending.id, "Cancelled: a stop command came in.");
               this.pending = null;
            }
            // A start or sell taken earlier in this tick must not take effect after the stop, even when it is "already off".
            this.host.cancelQueued();
            if (!CloudState.enabled(phase, this.host.retrying(), this.host.paused())) {
               this.out.completed(id, "Already off.");
            } else {
               this.host.stop("Stopped from the dashboard");
               this.out.completed(id, "Stopped.");
            }
         }
         case RemoteCommand.START -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world.");
            } else if (mining) {
               this.out.failed(id, "Coal mining is on. Stop it first.");
            } else if (running) {
               this.out.completed(id, "Already running.");
            } else {
               this.host.start();
               this.begin(id, type);
            }
         }
         case RemoteCommand.PAUSE -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world.");
            } else if (this.host.paused()) {
               this.out.completed(id, "Already paused.");
            } else if (mining) {
               this.out.failed(id, "Coal mining is on; only autofishing can be paused.");
            } else if (running || this.host.retrying()) {
               this.host.pause();
               this.out.completed(id, "Paused.");
            } else {
               this.out.failed(id, "Autofishing is not running, so there is nothing to pause.");
            }
         }
         case RemoteCommand.RESUME -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world.");
            } else if (running) {
               this.out.completed(id, "Already running.");
            } else if (!this.host.paused()) {
               this.out.failed(id, "Nothing is paused. Use Start to switch autofishing on.");
            } else {
               this.host.start();
               this.begin(id, type);
            }
         }
         case RemoteCommand.RESTART -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world.");
            } else if (mining) {
               this.out.failed(id, "Coal mining is on. Stop it first.");
            } else {
               this.host.restart();
               this.begin(id, type);
            }
         }
         case RemoteCommand.SELL -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world.");
            } else if (this.host.selling()) {
               this.out.failed(id, "Already selling.");
            } else if (!"FISH".equals(phase)) {
               this.out.failed(id, running ? "Busy right now (" + this.host.detail() + "). Try again when it is fishing."
                  : "Autofishing is not running. Start it first.");
            } else if (this.host.fishCount() == 0) {
               this.out.failed(id, "No fish to sell.");
            } else {
               this.host.sell();
               this.begin(id, type);
            }
         }
         case RemoteCommand.RETURN_TO_SPOT -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world.");
            } else if ("FISH".equals(phase)) {
               this.out.completed(id, "Already at the fishing spot.");
            } else {
               String problem = this.host.returnToSpot();
               if (problem != null) {
                  this.out.failed(id, problem);
               } else {
                  this.begin(id, type);
               }
            }
         }
         case RemoteCommand.SCREENSHOT -> {
            if (!world) {
               this.out.failed(id, "Minecraft is not in a world, so there is nothing to capture.");
            } else {
               String problem = this.host.screenshot(id);
               if (problem != null) {
                  this.out.failed(id, problem);
               } else {
                  this.begin(id, type);
               }
            }
         }
         case RemoteCommand.RESET_SESSION -> this.out.completed(id, this.host.resetSession());
         case RemoteCommand.SET_AUTO_SCREENSHOTS -> {
            JsonObject args = command.args();
            JsonElement enabled = args == null ? null : args.get("enabled");
            if (!(enabled instanceof JsonPrimitive p && p.isBoolean())) {
               this.out.failed(id, "The command needs \"enabled\": true or false.");
               return;
            }
            Integer interval = null;
            JsonElement raw = args.get("intervalSec");
            if (raw != null && !raw.isJsonNull()) {
               boolean number = raw instanceof JsonPrimitive q && q.isNumber();
               long value = number ? raw.getAsLong() : -1L;
               if (!number || value < CloudSettings.MIN_INTERVAL_SEC || value > CloudSettings.MAX_INTERVAL_SEC || raw.getAsDouble() != value) {
                  this.out.failed(id, "The interval must be a whole number of seconds from " + CloudSettings.MIN_INTERVAL_SEC + " to "
                     + CloudSettings.MAX_INTERVAL_SEC + ".");
                  return;
               }
               interval = (int)value;
            }
            this.out.completed(id, this.host.setAutoScreenshots(enabled.getAsBoolean(), interval));
         }
         case RemoteCommand.CHAT, RemoteCommand.COMMAND -> {
            String text = command.text();
            String problem = RemoteCommand.textProblem(type, text);
            if (problem != null) {
               this.out.failed(id, problem);
            } else if (!world) {
               this.out.failed(id, "Minecraft is not in a world, so nothing was sent.");
            } else if (RemoteCommand.CHAT.equals(type)) {
               this.host.sendChat(text);
               this.out.completed(id, "Sent.");
            } else {
               this.host.sendCommand(text);
               this.out.completed(id, "Sent /" + text.split(" ", 2)[0] + ".");
            }
         }
         default -> this.out.failed(id, "This version of the mod does not know that command.");
      }
   }

   private void begin(String id, String type) {
      this.pending = new Pending(id, type, this.host.now(), this.host.salesFinished());
   }

   /** Checks the running command; call once every client tick, before anything else acts. */
   void tick() {
      Pending p = this.pending;
      if (p == null) {
         return;
      }
      p.ticks++;
      long elapsed = this.host.now() - p.since;
      String phase = this.host.phase();
      boolean running = CloudState.running(phase);
      if (!this.host.inWorld() && !RemoteCommand.SCREENSHOT.equals(p.type)) {
         this.finish(false, "Minecraft left the world before this was done.");
         return;
      }
      switch (p.type) {
         case RemoteCommand.START, RemoteCommand.RESUME, RemoteCommand.RESTART -> {
            if (running) {
               this.finish(true, switch (p.type) {
                  case RemoteCommand.RESUME -> "Running again.";
                  case RemoteCommand.RESTART -> "Restarted.";
                  default -> "Autofishing is running.";
               });
            } else if (p.ticks >= 2 && !this.host.retrying()) {
               this.finish(false, reason("Autofishing did not start", this.host.lastMessage()));
            } else if (elapsed > START_TIMEOUT_MS) {
               this.finish(false, reason("Autofishing did not start within 30 seconds", this.host.lastMessage()));
            }
         }
         case RemoteCommand.SELL -> {
            if (this.host.salesFinished() != p.salesAtStart) {
               int sold = this.host.lastSaleCount();
               this.finish(true, "Sold " + sold + " fish.");
            } else if (this.host.selling()) {
               p.begun = true;
               if (elapsed > LONG_TIMEOUT_MS) {
                  this.finish(false, "Timed out: the sale is still not over.");
               }
            } else if (p.begun || p.ticks >= 2) {
               this.finish(false, reason("Selling stopped", this.host.lastMessage()));
            }
         }
         case RemoteCommand.RETURN_TO_SPOT -> {
            if ("FISH".equals(phase)) {
               this.finish(true, "Back at the fishing spot, fishing again.");
            } else if (!running) {
               this.finish(false, reason("Stopped on the way back", this.host.lastMessage()));
            } else if (elapsed > LONG_TIMEOUT_MS) {
               this.finish(false, "Timed out on the way back to the fishing spot.");
            }
         }
         case RemoteCommand.SCREENSHOT -> {
            if (elapsed > SCREENSHOT_TIMEOUT_MS) {
               this.finish(false, "The screenshot took too long to capture and upload.");
            }
         }
         default -> this.finish(true, "Done.");
      }
   }

   /** A screenshot asked for by a command was uploaded (ok, with its id) or not (with the reason). */
   void screenshotDone(String commandId, boolean ok, String idOrReason) {
      Pending p = this.pending;
      if (p == null || !RemoteCommand.SCREENSHOT.equals(p.type) || !p.id.equals(commandId)) {
         return;
      }
      this.finish(ok, ok ? "Screenshot uploaded (" + idOrReason + ")." : idOrReason);
   }

   private void finish(boolean ok, String message) {
      Pending p = this.pending;
      this.pending = null;
      if (p == null) {
         return;
      }
      if (ok) {
         this.out.completed(p.id, message);
      } else {
         this.out.failed(p.id, message);
      }
   }

   private static String reason(String what, String lastMessage) {
      if (lastMessage == null || lastMessage.isBlank()) {
         return what + ".";
      }
      return what + ": " + lastMessage;
   }
}
