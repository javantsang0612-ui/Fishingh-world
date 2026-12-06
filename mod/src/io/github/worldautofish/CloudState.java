package io.github.worldautofish;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import io.github.worldautofish.cloud.ProfitTracker;
import io.github.worldautofish.cloud.ScoreboardLines;

/**
 * Builds what the backend is told about the game (PROTOCOL.md sections 3 and 6) from plain values
 * the game side collected. No game classes here, so the rules can be tested outside the game.
 * Any thread; the values passed in must not change afterwards.
 */
final class CloudState {
   /**
    * What the game looked like at one moment, collected on the client thread.
    *
    * @param phase the name of AutoFishClient's phase ("OFF", "FISH", ...)
    * @param retrying stopped and about to start again by itself
    * @param paused paused from the dashboard (the session stays open)
    * @param messageAt when the mod's last message came (ms since the epoch), 0 for never
    * @param error the reason of the last stop that was not asked for, until fishing runs again; null for none
    * @param islandKind "shore", "void" or null
    */
   record Game(
      boolean inWorld, String server, String player, String phase, boolean retrying, boolean paused, String detail, String message, long messageAt,
      String error, String island, String islandKind, int invUsed, int invTotal, int fish) {
      /** Not in a world: nothing but the mod's own state is known. */
      static Game outside(String phase, boolean retrying, boolean paused, String detail, String message, long messageAt, String error) {
         return new Game(false, null, null, phase, retrying, paused, detail, message, messageAt, error, null, null, 0, 0, 0);
      }

      String status() {
         return CloudState.status(this.phase, this.retrying, this.paused, this.error != null);
      }

      boolean enabled() {
         return CloudState.enabled(this.phase, this.retrying, this.paused);
      }
   }

   private CloudState() {
   }

   /**
    * The protocol's {@code mod.status} for one of AutoFishClient's phases: "busy" for the other
    * automatic steps (multipliers, the chained crate), "selling" from leaving the water to sell
    * until the sale is over, "walking" while finding the water. Off: "paused" when paused
    * from the dashboard, "retrying" while waiting to start again by itself, "error" after a stop
    * that was not asked for, else "off".
    */
   static String status(String phase, boolean retrying, boolean paused, boolean error) {
      String p = phase == null ? "OFF" : phase;
      return switch (p) {
         case "FISH" -> "fishing";
         case "CRATE", "MULTIPLIER", "TRASH" -> "busy";
         case "LEAVE_WATER", "TO_VENDOR", "FACE_VENDOR", "OPEN_VENDOR", "OPEN_FISH_MENU", "DEPOSIT_FISH", "COMMIT_DEPOSIT", "WAIT_FOR_SALE" -> "selling";
         case "FIND_SHORE", "TO_SHORE", "ENTER_WATER" -> "walking";
         case "RETURN" -> "returning";
         case "MINE_COAL" -> "mining";
         default -> paused ? "paused" : retrying ? "retrying" : error ? "error" : "off";
      };
   }

   /** Autofishing is switched on: running, paused, or waiting to start again by itself. */
   static boolean enabled(String phase, boolean retrying, boolean paused) {
      return phase != null && !"OFF".equals(phase) || retrying || paused;
   }

   /**
    * On the way to another island by a server transfer: the old world is gone, the new one is not
    * there yet, and the routine's session carries on (AutoFishClient keeps it on outside a world
    * only for such a move). The routine is not off meanwhile; it looks for the water on arrival.
    */
   static boolean betweenServers(boolean inWorld, boolean sessionOn) {
      return !inWorld && sessionOn;
   }

   /** The phase reported while {@link #betweenServers}: the search for the water it carries on with, unless it waits to start again. */
   static String phaseBetweenServers(String phase, boolean retrying) {
      return retrying ? phase : "FIND_SHORE";
   }

   /**
    * The activity kind a start of the routine is reported as: "resumed" after a pause from the
    * dashboard, "retry" when it starts again by itself, else "fishing_started". Null when it is
    * not autofishing that started: a sale started by hand (the sell key or the control page) while
    * autofishing was off runs without a session.
    */
   static String startActivity(boolean sessionOn, boolean paused, String lastStatus) {
      if (!sessionOn) {
         return null;
      }
      return paused ? "resumed" : "retrying".equals(lastStatus) ? "retry" : "fishing_started";
   }

   /** Automatic screenshots are taken only while they are on and the link to the website is up: switched on, paired and not disconnected by hand. */
   static boolean autoScreenshots(boolean wanted, boolean linkStarted, boolean linkEnabled, boolean paired) {
      return wanted && linkStarted && linkEnabled && paired;
   }

   /** Why a session ended, when nothing more precise was recorded: the last stop's text of this session, else "Stopped". */
   static String endReason(String recorded, boolean inWorld, String lastStopText) {
      return recorded != null ? recorded : !inWorld ? "Disconnected from the server" : lastStopText != null ? lastStopText : "Stopped";
   }

   /** The mod is doing its job (fishing, selling, walking): what counts as active time in a session. */
   static boolean active(String phase, boolean paused) {
      return !paused && phase != null && !"OFF".equals(phase) && !"MINE_COAL".equals(phase);
   }

   /** Fishing runs (or walks, sells, returns): not off, not mining, not paused. */
   static boolean running(String phase) {
      return phase != null && !"OFF".equals(phase) && !"MINE_COAL".equals(phase);
   }

   /**
    * The whole state snapshot (PROTOCOL.md section 3).
    *
    * @param session the open session, or null
    * @param board what the sidebar showed, or null when nothing was read
    * @param source "scoreboard" or "chat"
    */
   static JsonObject state(
      Game game, ProfitTracker.SessionRecord session, ProfitTracker.Totals totals, long lastCatchAt, boolean autoShots, int intervalSec, long lastShotAt,
      ScoreboardLines.Reading board, String source) {
      JsonObject json = new JsonObject();
      json.addProperty("inWorld", game.inWorld());
      json.addProperty("server", game.server());
      json.addProperty("player", game.player());
      JsonObject mod = new JsonObject();
      mod.addProperty("enabled", game.enabled());
      mod.addProperty("status", game.status());
      mod.addProperty("detail", game.detail());
      mod.addProperty("message", game.message());
      if (game.messageAt() > 0L) {
         mod.addProperty("messageAt", game.messageAt());
      } else {
         mod.add("messageAt", JsonNull.INSTANCE);
      }
      mod.addProperty("error", game.error());
      json.add("mod", mod);
      json.addProperty("island", game.inWorld() ? game.island() : null);
      json.addProperty("islandKind", game.inWorld() ? game.islandKind() : null);
      if (game.inWorld()) {
         JsonObject inventory = new JsonObject();
         inventory.addProperty("used", game.invUsed());
         inventory.addProperty("total", game.invTotal());
         inventory.addProperty("free", Math.max(0, game.invTotal() - game.invUsed()));
         inventory.addProperty("fish", game.fish());
         json.add("inventory", inventory);
      } else {
         json.add("inventory", JsonNull.INSTANCE);
      }
      json.add("session", session == null ? JsonNull.INSTANCE : session.toStateJson());
      json.add("totals", totals.toJson());
      if (lastCatchAt > 0L) {
         json.addProperty("lastCatchAt", lastCatchAt);
      } else {
         json.add("lastCatchAt", JsonNull.INSTANCE);
      }
      JsonObject shots = new JsonObject();
      shots.addProperty("auto", autoShots);
      shots.addProperty("intervalSec", intervalSec);
      if (lastShotAt > 0L) {
         shots.addProperty("lastAt", lastShotAt);
      } else {
         shots.add("lastAt", JsonNull.INSTANCE);
      }
      json.add("screenshots", shots);
      json.add("scoreboard", board == null ? JsonNull.INSTANCE : board.toJson(source));
      return json;
   }

   /** A "sample" event's data: the tracker's counters plus what the game side knows (status, island, inventory). */
   static JsonObject sample(ProfitTracker.Sample sample, Game game) {
      JsonObject json = sample.toJson();
      json.addProperty("status", game == null ? "off" : game.status());
      json.addProperty("island", game == null || !game.inWorld() ? null : game.island());
      json.addProperty("invUsed", game == null ? 0 : game.invUsed());
      json.addProperty("invTotal", game == null ? 0 : game.invTotal());
      return json;
   }

   /** An "activity" event's data. {@code level} is "info", "warn" or "error"; {@code extra} may be null. */
   static JsonObject activity(String kind, String level, String text, JsonObject extra) {
      JsonObject json = new JsonObject();
      json.addProperty("kind", kind);
      json.addProperty("level", level);
      json.addProperty("text", ChatSpans.redact(text));
      json.add("extra", extra == null ? new JsonObject() : extra);
      return json;
   }
}
