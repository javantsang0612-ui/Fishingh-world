package io.github.worldautofish;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.worldautofish.cloud.CloudSettings;
import io.github.worldautofish.cloud.ProfitTracker;
import io.github.worldautofish.cloud.RemoteCommand;
import io.github.worldautofish.cloud.ScoreboardLines;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Tests of the game-side glue that needs no running game: the state snapshot and its status
 * rules, chat spans and masking, chat earnings, the screenshot timer, the HUD's config and rows,
 * and the dashboard's commands against a stand-in for the game. Run by build.sh with
 * {@code -Dmod.src=<mod/src>}. Prints PASS / FAIL lines, then "ALL PASSED" or the failures.
 */
public class GlueTests {
   static int fails;
   static int checks;

   static void check(String what, Object got, Object want) {
      boolean ok = Objects.equals(got, want);
      checks++;
      if (!ok) {
         fails++;
      }
      System.out.println((ok ? "PASS " : "FAIL ") + what + " -> " + got + (ok ? "" : " (wanted " + want + ")"));
   }

   static BigDecimal bd(String text) {
      return new BigDecimal(text);
   }

   public static void main(String[] args) throws Exception {
      version();
      status();
      state();
      chatSpans();
      chatEarnings();
      screenshots();
      hudConfig();
      hudLines();
      commands();
      lang();
      System.out.println(fails == 0 ? "ALL PASSED (" + checks + " checks)" : fails + " FAILED of " + checks + " checks");
      System.exit(fails == 0 ? 0 : 1);
   }

   static Path src() {
      String given = System.getProperty("mod.src");
      return given == null ? Path.of("mod/src") : Path.of(given);
   }

   // ---------------------------------------------------------------- Version

   static void version() throws Exception {
      JsonObject mod = JsonParser.parseString(Files.readString(src().resolve("fabric.mod.json"))).getAsJsonObject();
      check("version: fabric.mod.json and the version the link reports agree", mod.get("version").getAsString(), ModVersion.VERSION);
      check("version: 1.16.7", ModVersion.VERSION, "1.16.7");
      // /trash rounds: done again until no junk is left (a click lost to lag), no set number of tries.
      TrashRounds rounds = new TrashRounds();
      rounds.start(40);
      boolean going = true;
      for (int left = 39; left >= 1; left--) {
         rounds.tried();
         going &= rounds.again(left);
      }
      check("trash: keeps going while each try gets some junk out (39 tries)", going, true);
      check("trash: no wait after a try that got junk out", rounds.waitTicks(), 0);
      check("trash: no junk left -> done", rounds.again(0), false);
      check("trash: junk gone counted from the start of the round", rounds.gone(1), 39);
      rounds.start(5);
      check("trash: a new round starts its tries again", rounds.tries(), 0);
      int stuckTries = 0;
      while (rounds.again(5)) {
         stuckTries++;
      }
      check("trash: tries that get nothing out wait longer each time", rounds.waitTicks() >= 20, true);
      check("trash: leaves it for later only after 8 tries in a row got nothing out", stuckTries, TrashRounds.STUCK_TRIES - 1);
      rounds.start(5);
      rounds.again(5);
      rounds.again(5);
      check("trash: a try that gets junk out ends the waiting", rounds.again(4) && rounds.waitTicks() == 0, true);
   }

   // ---------------------------------------------------------------- Status

   static void status() {
      check("status: FISH is fishing", CloudState.status("FISH", false, false, false), "fishing");
      // PROTOCOL.md section 3: "busy" is another automatic step (multipliers, the chained crate).
      for (String phase : List.of("CRATE", "MULTIPLIER")) {
         check("status: " + phase + " is busy", CloudState.status(phase, false, false, false), "busy");
      }
      for (String phase : List.of("LEAVE_WATER", "TO_VENDOR", "FACE_VENDOR", "OPEN_VENDOR", "OPEN_FISH_MENU", "DEPOSIT_FISH", "COMMIT_DEPOSIT", "WAIT_FOR_SALE")) {
         check("status: " + phase + " is selling", CloudState.status(phase, false, false, false), "selling");
      }
      for (String phase : List.of("FIND_SHORE", "TO_SHORE", "ENTER_WATER")) {
         check("status: " + phase + " is walking", CloudState.status(phase, false, false, false), "walking");
      }
      check("status: busy has its own colour on the HUD", HudLines.statusColor("busy") != HudLines.statusColor("off"), true);
      check("enabled: busy counts as on", CloudState.enabled("CRATE", false, false), true);
      check("status: RETURN is returning", CloudState.status("RETURN", false, false, false), "returning");
      check("status: MINE_COAL is mining", CloudState.status("MINE_COAL", false, false, false), "mining");
      check("status: off", CloudState.status("OFF", false, false, false), "off");
      check("status: off, about to start again", CloudState.status("OFF", true, false, true), "retrying");
      check("status: off, paused", CloudState.status("OFF", false, true, false), "paused");
      check("status: off after a problem", CloudState.status("OFF", false, false, true), "error");
      check("status: running wins over an old error", CloudState.status("FISH", false, false, true), "fishing");
      check("enabled: off", CloudState.enabled("OFF", false, false), false);
      check("enabled: waiting to start again", CloudState.enabled("OFF", true, false), true);
      check("enabled: paused", CloudState.enabled("OFF", false, true), true);
      check("enabled: fishing", CloudState.enabled("FISH", false, false), true);
      check("active: fishing", CloudState.active("FISH", false), true);
      check("active: selling", CloudState.active("DEPOSIT_FISH", false), true);
      check("active: not mining", CloudState.active("MINE_COAL", false), false);
      check("active: not off", CloudState.active("OFF", false), false);
      check("running: walking back counts", CloudState.running("RETURN"), true);
      check("running: mining does not", CloudState.running("MINE_COAL"), false);

      // A server transfer to another island: off for a moment, still switched on.
      check("between servers: out of a world with the session on", CloudState.betweenServers(false, true), true);
      check("between servers: not after leaving the server (session over)", CloudState.betweenServers(false, false), false);
      check("between servers: not in a world", CloudState.betweenServers(true, true), false);
      String moving = CloudState.phaseBetweenServers("OFF", false);
      check("between servers: reported as walking and on", CloudState.status(moving, false, false, false) + " " + CloudState.enabled(moving, false, false),
         "walking true");
      String movingRetry = CloudState.phaseBetweenServers("OFF", true);
      check("between servers: still waiting to start again", CloudState.status(movingRetry, true, false, false), "retrying");

      // What a start of the routine is reported as.
      check("start activity: switched on", CloudState.startActivity(true, false, "off"), "fishing_started");
      check("start activity: after an error stop", CloudState.startActivity(true, false, "error"), "fishing_started");
      check("start activity: starting again by itself", CloudState.startActivity(true, false, "retrying"), "retry");
      check("start activity: resumed", CloudState.startActivity(true, true, "paused"), "resumed");
      check("start activity: a sale started by hand while off is no fishing start", CloudState.startActivity(false, false, "off"), null);
      check("start activity: nor while paused", CloudState.startActivity(false, true, "paused"), null);

      // Automatic screenshots only while the link is up.
      check("auto screenshots: on, started, switched on and paired", CloudState.autoScreenshots(true, true, true, true), true);
      check("auto screenshots: not when switched off in the settings", CloudState.autoScreenshots(false, true, true, true), false);
      check("auto screenshots: not after Disconnect", CloudState.autoScreenshots(true, false, true, true), false);
      check("auto screenshots: not with the integration off", CloudState.autoScreenshots(true, true, false, true), false);
      check("auto screenshots: not unpaired", CloudState.autoScreenshots(true, true, true, false), false);

      // A session's end reason.
      check("end reason: the recorded one", CloudState.endReason("Stopped from the dashboard", true, "x"), "Stopped from the dashboard");
      check("end reason: out of a world", CloudState.endReason(null, false, "x"), "Disconnected from the server");
      check("end reason: the last stop of this session", CloudState.endReason(null, true, "The bobber is out of water."), "The bobber is out of water.");
      check("end reason: none recorded (an earlier session's stop is forgotten at the start)", CloudState.endReason(null, true, null), "Stopped");
   }

   // ---------------------------------------------------------------- The snapshot

   static void state() {
      CloudState.Game game = new CloudState.Game(true, "play.example.net", "Steve", "FISH", false, false, "Fishing", "Sold 21 fish.", 1_800_000_000_000L,
         null, "Sakura Island", "shore", 23, 36, 14);
      ProfitTracker.SessionRecord session = new ProfitTracker.SessionRecord("s-1", 1_799_999_000_000L, null, 9258L, 9001L, 257L, bd("15840000"),
         bd("248500"), 1284L, 3842L, 4, null, false, 1_800_000_000_000L);
      ProfitTracker.Totals totals = new ProfitTracker.Totals(bd("981234567890"), bd("5123456"), 99123L, 20112L, 412345L, 37L);
      ScoreboardLines.Reading board = ScoreboardLines.read("PINK PRISON", List.of("Money Made: $15.84M", "Tokens: 248.5K"), "", "");
      JsonObject json = CloudState.state(game, session, totals, 1_799_999_990_000L, true, 1200, 0L, board, "scoreboard");
      check("state: top level fields", new ArrayList<>(json.keySet()),
         List.of("inWorld", "server", "player", "mod", "island", "islandKind", "inventory", "session", "totals", "lastCatchAt", "screenshots", "scoreboard"));
      check("state: mod", json.get("mod").toString(),
         "{\"enabled\":true,\"status\":\"fishing\",\"detail\":\"Fishing\",\"message\":\"Sold 21 fish.\",\"messageAt\":1800000000000,\"error\":null}");
      check("state: inventory", json.get("inventory").toString(), "{\"used\":23,\"total\":36,\"free\":13,\"fish\":14}");
      check("state: session", json.get("session").toString(),
         "{\"id\":\"s-1\",\"startedAt\":1799999000000,\"durationSec\":9258,\"activeSec\":9001,\"idleSec\":257,\"money\":\"15840000\",\"tokens\":\"248500\",\"fish\":1284,\"sold\":3842,\"islandSwitches\":4}");
      check("state: totals as decimal strings", json.getAsJsonObject("totals").get("money").getAsString(), "981234567890");
      check("state: screenshots, none yet", json.get("screenshots").toString(), "{\"auto\":true,\"intervalSec\":1200,\"lastAt\":null}");
      check("state: scoreboard", json.getAsJsonObject("scoreboard").get("money").getAsString() + " " + json.getAsJsonObject("scoreboard").get("source").getAsString(),
         "15840000 scoreboard");
      check("state: island", json.get("island").getAsString() + " " + json.get("islandKind").getAsString(), "Sakura Island shore");

      CloudState.Game away = CloudState.Game.outside("OFF", false, false, "Off", null, 0L, "The bobber is out of water.");
      JsonObject off = CloudState.state(away, null, totals, 0L, false, 600, 1_800_000_000_000L, null, "chat");
      check("state outside a world: nulls", off.get("server").isJsonNull() + " " + off.get("player").isJsonNull() + " " + off.get("island").isJsonNull() + " "
         + off.get("inventory").isJsonNull() + " " + off.get("session").isJsonNull() + " " + off.get("lastCatchAt").isJsonNull() + " "
         + off.get("scoreboard").isJsonNull() + " " + off.getAsJsonObject("mod").get("messageAt").isJsonNull(), "true true true true true true true true");
      check("state outside a world: status error with its reason", off.getAsJsonObject("mod").get("status").getAsString() + " / "
         + off.getAsJsonObject("mod").get("error").getAsString(), "error / The bobber is out of water.");
      check("state: in world is false", off.get("inWorld").getAsBoolean(), false);

      ProfitTracker.Sample sample = new ProfitTracker.Sample("t-1", bd("981234567890"), bd("5123456"), 99123L, 20112L, 412345L, "s-1", 1L);
      JsonObject data = CloudState.sample(sample, game);
      check("sample: the game's fields are added", data.toString(),
         "{\"trackerId\":\"t-1\",\"money\":\"981234567890\",\"tokens\":\"5123456\",\"fish\":99123,\"sold\":20112,\"fishingSec\":412345,\"sessionId\":\"s-1\","
            + "\"status\":\"fishing\",\"island\":\"Sakura Island\",\"invUsed\":23,\"invTotal\":36}");
      JsonObject activity = CloudState.activity("sold", "info", "Sold 21 fish for $5.", null);
      check("activity: shape", activity.toString(), "{\"kind\":\"sold\",\"level\":\"info\",\"text\":\"Sold 21 fish for $5.\",\"extra\":{}}");
   }

   // ---------------------------------------------------------------- Chat

   static void chatSpans() {
      ChatSpans line = new ChatSpans();
      line.add("[VIP] ", 0x55FFFF, true, false, false, false, false);
      line.add("Steve", 0x55FFFF, true, false, false, false, false);
      line.add(": hi ", -1, false, false, false, false, false);
      line.add("there", -1, false, true, true, true, true);
      JsonObject event = line.toEvent("player", "Steve");
      check("spans: text", event.get("text").getAsString(), "[VIP] Steve: hi there");
      check("spans: equal neighbours joined, styles kept", event.get("spans").toString(),
         "[{\"text\":\"[VIP] Steve\",\"color\":\"#55ffff\",\"bold\":true},{\"text\":\": hi \"},"
            + "{\"text\":\"there\",\"italic\":true,\"underlined\":true,\"strikethrough\":true,\"obfuscated\":true}]");
      check("spans: kind and sender", event.get("kind").getAsString() + " " + event.get("sender").getAsString(), "player Steve");

      ChatSpans legacy = new ChatSpans();
      legacy.add("§aGreen §lbold\nnext", -1, false, false, false, false, false);
      check("spans: legacy codes and line breaks go", legacy.text(), "Green bold next");

      ChatSpans longLine = new ChatSpans();
      for (int i = 0; i < 500; i++) {
         longLine.add("word ", i % 2 == 0 ? 0xFF0000 : 0x00FF00, false, false, false, false, false);
      }
      JsonObject big = longLine.toEvent("system", null);
      check("spans: a long line is cut", big.get("text").getAsString().length(), ChatSpans.MAX_TEXT);
      check("spans: and has a bounded number of spans", big.getAsJsonArray("spans").size(), ChatSpans.MAX_SPANS);
      check("spans: no sender is null", big.get("sender").isJsonNull(), true);

      ChatSpans secret = new ChatSpans();
      secret.add("Backend: https://", 0xFFFFFF, false, false, false, false, false);
      secret.add("admin:hunter2@cloud.example.org/x", 0xFF0000, false, false, false, false, false);
      JsonObject masked = secret.toEvent("mod", null);
      check("redact: credentials in an address", masked.get("text").getAsString(), "Backend: https://***@cloud.example.org/x");
      check("redact: the spans are one plain span then", masked.get("spans").toString(), "[{\"text\":\"Backend: https://***@cloud.example.org/x\"}]");
      check("redact: a bearer token", ChatSpans.redact("Authorization: Bearer abcdefghijklmnop123"), "Authorization: Bearer ***");
      check("redact: a token parameter", ChatSpans.redact("wss://x.org/ws?token=abcdefghijk123"), "wss://x.org/ws?token=***");
      check("redact: ordinary text stays", ChatSpans.redact("Sold 21 fish for $276.97B + 11.04K tokens."), "Sold 21 fish for $276.97B + 11.04K tokens.");
      check("redact: null", ChatSpans.redact(null), null);
      JsonObject mod = ChatSpans.modLine("Autofishing on. Going to the fishing spot.");
      check("mod line", mod.toString(), "{\"kind\":\"mod\",\"sender\":null,\"text\":\"Autofishing on. Going to the fishing spot.\","
         + "\"spans\":[{\"text\":\"Autofishing on. Going to the fishing spot.\"}]}");
   }

   static void chatEarnings() {
      ChatEarnings e = new ChatEarnings();
      ChatEarnings.Gain sold = e.sold(1000L, bd("489550000000"), bd("15460"));
      check("earnings: a sale line counts", sold.money() + " " + sold.tokens(), "489550000000 15460");
      check("earnings: its +$ twin does not", e.money(2000L, bd("489550000000")), null);
      check("earnings: its +tokens twin does not", e.tokens(2500L, bd("15460")), null);
      check("earnings: a later +$ line counts", e.money(4000L, bd("5")), bd("5"));
      ChatEarnings f = new ChatEarnings();
      check("earnings: +$ first counts", f.money(1000L, bd("100")), bd("100"));
      check("earnings: +tokens first counts", f.tokens(1100L, bd("7")), bd("7"));
      ChatEarnings.Gain twin = f.sold(1500L, bd("100"), bd("7"));
      check("earnings: then the sale line adds nothing", twin.money() + " " + twin.tokens(), "null null");
      ChatEarnings g = new ChatEarnings();
      g.sold(1000L, bd("1"), null);
      check("earnings: a +$ line long after a sale counts", g.money(1000L + ChatEarnings.TWIN_MS + 1L, bd("9")), bd("9"));
      check("earnings: a +tokens line after a sale without tokens counts", g.tokens(1200L, bd("3")), bd("3"));
      ChatEarnings h = new ChatEarnings();
      h.sold(1000L, bd("1"), null);
      check("earnings: only one twin is skipped", h.money(1100L, bd("1")) + " " + h.money(1200L, bd("1")), "null 1");
   }

   static void screenshots() {
      ScreenshotSchedule s = new ScreenshotSchedule();
      long t = 1_000_000L;
      check("shots: not in a world, never due", s.due(t, true, 60), false);
      s.world(t, true);
      check("shots: not at once on joining", s.due(t + 1000L, true, 60), false);
      check("shots: due an interval after joining", s.due(t + 60_000L, true, 60), true);
      check("shots: never when switched off", s.due(t + 600_000L, false, 60), false);
      s.taken(t + 60_000L);
      check("shots: counted from the last one", s.due(t + 100_000L, true, 60) + " " + s.due(t + 120_000L, true, 60), "false true");
      s.retrySoon(t + 120_000L, 1200);
      check("shots: after a failure, again in a minute", s.due(t + 170_000L, true, 1200) + " " + s.due(t + 180_000L, true, 1200), "false true");
      s.world(t + 200_000L, false);
      check("shots: leaving the world stops them", s.due(t + 10_000_000L, true, 60), false);
      check("shots: last time kept", s.lastAt() > 0L, true);
   }

   // ---------------------------------------------------------------- HUD

   static void hudConfig() throws Exception {
      HudConfig c = new HudConfig();
      check("hud: defaults", c.visible + " " + c.compact + " " + c.anchor + " " + c.x + "," + c.y + " " + c.scale, "true false TOP_LEFT 4,4 1.0");
      check("hud: every line on by default", HudConfig.LINES.stream().allMatch(c::shows), true);
      check("hud: default place is top left", List.of(c.position(427, 240, 100, 80)[0], c.position(427, 240, 100, 80)[1]), List.of(4, 4));
      c.setScale(5.0);
      check("hud: scale capped at 2", c.scale, 2.0F);
      c.setScale(0.1);
      check("hud: scale at least 0.5", c.scale, 0.5F);
      c.setOpacity(-1.0);
      check("hud: opacity at least 0", c.opacity, 0.0F);
      c.setOpacity(Double.NaN);
      check("hud: opacity NaN falls back", c.opacity, 0.65F);
      c.moveTo(300, 150, 427, 240, 100, 80);
      check("hud: dragged to the lower right", c.anchor + " " + c.x + "," + c.y, "BOTTOM_RIGHT 27,10");
      check("hud: and stays there on the same screen", List.of(c.position(427, 240, 100, 80)[0], c.position(427, 240, 100, 80)[1]), List.of(300, 150));
      check("hud: and keeps its corner on a wider screen", c.position(854, 480, 100, 80)[0] + "," + c.position(854, 480, 100, 80)[1], "727,390");
      c.moveTo(-50, 1000, 427, 240, 100, 80);
      check("hud: dragged off the screen is kept on it", c.anchor + " " + c.x + "," + c.y, "BOTTOM_LEFT 0,0");
      c.moveTo(320, 2, 427, 240, 100, 80);
      check("hud: top right", c.anchor + " " + c.x + "," + c.y, "TOP_RIGHT 7,2");
      check("hud: a panel larger than the screen sits at 0,0", c.position(50, 50, 100, 80)[0] + "," + c.position(50, 50, 100, 80)[1], "0,0");
      c.compact = true;
      c.show("fish", false);
      c.setScale(1.5);
      HudConfig back = HudConfig.fromJson(c.toJson());
      check("hud: saved and read back", back.toJson(), c.toJson());
      check("hud: json", c.toJson().get("layout").getAsString() + " " + c.toJson().get("anchor").getAsString() + " " + c.toJson().getAsJsonObject("lines").get("fish"),
         "compact top_right false");
      HudConfig lenient = HudConfig.fromJson(JsonParser.parseString("{\"scale\":\"big\",\"anchor\":\"middle\",\"x\":-5,\"lines\":{\"money\":false}}").getAsJsonObject());
      check("hud: wrong values keep their defaults", lenient.scale + " " + lenient.anchor + " " + lenient.x + " " + lenient.shows("money") + " " + lenient.shows("tokens"),
         "1.0 TOP_LEFT 0 false true");
      Path dir = Files.createTempDirectory("gluetests");
      Path file = dir.resolve("hud.json");
      HudConfig.save(file, c.toJson());
      check("hud: file round trip", HudConfig.load(file).toJson(), c.toJson());
      Files.writeString(file, "{not json");
      check("hud: a damaged file gives the defaults", HudConfig.load(file).toJson(), new HudConfig().toJson());
      check("hud: a missing file gives the defaults", HudConfig.load(dir.resolve("none.json")).toJson(), new HudConfig().toJson());
      c.reset();
      check("hud: reset", c.anchor + " " + c.compact + " " + c.shows("fish") + " " + c.scale, "TOP_LEFT false true 1.0");
   }

   static void hudLines() {
      HudLines.Data d = new HudLines.Data("fishing", true, 9258L, bd("489550000000"), bd("248500"), bd("737000000000"), bd("6160000"), bd("96630"), 1284L,
         3842L, 27, 36, "offline");
      HudConfig c = new HudConfig();
      List<HudLines.Row> rows = HudLines.rows(d, c);
      check("hud rows: one per line when expanded", rows.size(), HudConfig.LINES.size());
      check("hud rows: status", rows.get(0).valueKey() + " " + Integer.toHexString(rows.get(0).color()), "world_autofish.status.fishing 55ff55");
      check("hud rows: session time", rows.get(1).value(), "02h 34m 18s");
      check("hud rows: money like the server writes it", rows.get(2).value(), "$489.55B");
      check("hud rows: tokens", rows.get(3).value(), "248.5K");
      check("hud rows: combined", rows.get(4).value(), "$737B");
      check("hud rows: rates", rows.get(5).value() + " " + rows.get(6).value(), "$6.16M/h 96.63K/h");
      check("hud rows: fish and sold", rows.get(7).value() + " " + rows.get(8).value(), "1,284 3,842");
      check("hud rows: inventory percent", rows.get(9).value(), "75%");
      check("hud rows: connection", rows.get(10).valueKey(), "world_autofish.connection.offline");
      c.show("combined", false);
      c.show("connection", false);
      check("hud rows: switched-off lines are left out", HudLines.rows(d, c).size(), HudConfig.LINES.size() - 2);
      c.compact = true;
      List<HudLines.Row> compact = HudLines.rows(d, c);
      check("hud rows: compact has no labels", compact.stream().allMatch(r -> r.labelKey() == null), true);
      check("hud rows: compact joins money and tokens", compact.get(2).value(), "$489.55B  248.5K T");
      check("hud rows: compact is shorter", compact.size() < HudConfig.LINES.size() - 2, true);
      HudLines.Data none = new HudLines.Data("off", false, -1L, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L, 0L, 0, 0,
         "disabled");
      List<HudLines.Row> empty = HudLines.rows(none, new HudConfig());
      check("hud rows: no session shows a dash", empty.get(1).value(), "-");
      check("hud rows: unknown inventory is 0%", empty.get(9).value(), "0%");
      check("inventory percent: full", HudLines.inventoryPercent(36, 36), 100);
      check("inventory percent: half", HudLines.inventoryPercent(18, 36), 50);
   }

   // ---------------------------------------------------------------- Commands

   /** A stand-in for the game: the routine's phase and what the commands did to it. */
   static final class FakeGame implements CommandRunner.Host {
      long now = 1_800_000_000_000L;
      boolean world = true;
      String phase = "OFF";
      boolean retrying;
      boolean paused;
      int fish = 10;
      String lastMessage = "";
      long sales;
      int lastSale;
      String returnProblem;
      String shotProblem;
      /** A Start or Sell press waiting for the routine's next tick. */
      boolean queuedStart;
      boolean queuedSell;
      final List<String> did = new ArrayList<>();

      @Override
      public long now() {
         return this.now;
      }

      @Override
      public boolean inWorld() {
         return this.world;
      }

      @Override
      public String phase() {
         return this.phase;
      }

      @Override
      public boolean retrying() {
         return this.retrying;
      }

      @Override
      public boolean paused() {
         return this.paused;
      }

      @Override
      public boolean selling() {
         return CloudState.status(this.phase, false, false, false).equals("selling") || this.phase.equals("RETURN") || this.phase.equals("LEAVE_WATER");
      }

      @Override
      public int fishCount() {
         return this.fish;
      }

      @Override
      public String detail() {
         return "Using multipliers";
      }

      @Override
      public String lastMessage() {
         return this.lastMessage;
      }

      @Override
      public long salesFinished() {
         return this.sales;
      }

      @Override
      public int lastSaleCount() {
         return this.lastSale;
      }

      @Override
      public void start() {
         this.did.add("start");
         this.queuedStart = true;
      }

      @Override
      public void cancelQueued() {
         this.queuedStart = false;
         this.queuedSell = false;
      }

      @Override
      public void stop(String endReason) {
         this.did.add("stop:" + endReason);
         this.phase = "OFF";
         this.retrying = false;
         this.paused = false;
      }

      @Override
      public void pause() {
         this.did.add("pause");
         this.phase = "OFF";
         this.paused = true;
      }

      @Override
      public void restart() {
         this.did.add("restart");
         this.phase = "OFF";
         this.retrying = true;
      }

      @Override
      public void sell() {
         this.did.add("sell");
         this.queuedSell = true;
      }

      @Override
      public String returnToSpot() {
         this.did.add("return");
         return this.returnProblem;
      }

      @Override
      public String screenshot(String commandId) {
         this.did.add("screenshot:" + commandId);
         return this.shotProblem;
      }

      @Override
      public String resetSession() {
         this.did.add("reset");
         return "Session statistics reset.";
      }

      @Override
      public String setAutoScreenshots(boolean enabled, Integer intervalSec) {
         this.did.add("shots:" + enabled + ":" + intervalSec);
         return enabled ? "on" : "off";
      }

      @Override
      public void sendChat(String text) {
         this.did.add("chat:" + text);
      }

      @Override
      public void sendCommand(String text) {
         this.did.add("command:" + text);
      }
   }

   /** What the backend was told. */
   static final class Told implements CommandRunner.Reporter {
      final List<String> lines = new ArrayList<>();

      @Override
      public void executing(String id, String message) {
         this.lines.add(id + " executing");
      }

      @Override
      public void completed(String id, String message) {
         this.lines.add(id + " completed " + message);
      }

      @Override
      public void failed(String id, String message) {
         this.lines.add(id + " failed " + message);
      }

      String last() {
         return this.lines.isEmpty() ? null : this.lines.get(this.lines.size() - 1);
      }
   }

   static int seq;

   static RemoteCommand cmd(String type, String argsJson) {
      seq++;
      JsonObject args = argsJson == null ? new JsonObject() : JsonParser.parseString(argsJson).getAsJsonObject();
      return new RemoteCommand("c" + seq, seq, type, args, 0L, Long.MAX_VALUE);
   }

   static void commands() {
      FakeGame game = new FakeGame();
      Told told = new Told();
      CommandRunner runner = new CommandRunner(game, told);

      // start: from off it presses Start, and completes once the routine runs.
      RemoteCommand start = cmd(RemoteCommand.START, null);
      runner.accept(start);
      check("start: executing, then Start is pressed", told.lines.get(0) + " / " + game.did, start.id() + " executing / [start]");
      check("start: still running while the press takes effect", runner.busy() + " " + told.lines.size(), "true 1");
      game.phase = "FIND_SHORE";
      runner.tick();
      check("start: completed once it runs", told.last(), start.id() + " completed Autofishing is running.");
      RemoteCommand again = cmd(RemoteCommand.START, null);
      runner.accept(again);
      check("start: already running", told.last(), again.id() + " completed Already running.");
      check("start: no second press", game.did, List.of("start"));

      // start that does not take: the reason is the mod's message.
      game.phase = "OFF";
      game.lastMessage = "Hold a fishing rod first.";
      RemoteCommand noRod = cmd(RemoteCommand.START, null);
      runner.accept(noRod);
      runner.tick();
      check("start: not yet failed after one tick", runner.busy(), true);
      runner.tick();
      check("start: fails with the mod's reason", told.last(), noRod.id() + " failed Autofishing did not start: Hold a fishing rod first.");

      // start while waiting for a menu (retrying) waits, up to a limit.
      RemoteCommand waits = cmd(RemoteCommand.START, null);
      runner.accept(waits);
      game.retrying = true;
      runner.tick();
      runner.tick();
      runner.tick();
      check("start: waits while it is about to start", runner.busy(), true);
      game.now += CommandRunner.START_TIMEOUT_MS + 1L;
      runner.tick();
      check("start: gives up after the limit", told.last().startsWith(waits.id() + " failed Autofishing did not start within 30 seconds"), true);
      game.retrying = false;

      // not in a world.
      game.world = false;
      RemoteCommand away = cmd(RemoteCommand.START, null);
      runner.accept(away);
      check("start: not in a world", told.last(), away.id() + " failed Minecraft is not in a world.");
      RemoteCommand chatAway = cmd(RemoteCommand.CHAT, "{\"text\":\"hello\"}");
      runner.accept(chatAway);
      check("chat: not in a world", told.last(), chatAway.id() + " failed Minecraft is not in a world, so nothing was sent.");
      game.world = true;

      // mining.
      game.phase = "MINE_COAL";
      RemoteCommand mining = cmd(RemoteCommand.START, null);
      runner.accept(mining);
      check("start: refused while mining", told.last(), mining.id() + " failed Coal mining is on. Stop it first.");
      game.phase = "OFF";

      // stop.
      RemoteCommand off = cmd(RemoteCommand.STOP, null);
      runner.accept(off);
      check("stop: already off", told.last(), off.id() + " completed Already off.");

      // start and stop handled in the same tick: the Start press must not take effect after the stop.
      game.queuedStart = false;
      RemoteCommand quickStart = cmd(RemoteCommand.START, null);
      runner.accept(quickStart);
      check("stop in the same tick: the start is pressed", game.queuedStart, true);
      RemoteCommand quickStop = cmd(RemoteCommand.STOP, null);
      runner.accept(quickStop);
      check("stop in the same tick: the start fails, the stop answers already off, the press is forgotten",
         told.lines.get(told.lines.size() - 2) + " / " + told.last() + " / " + game.queuedStart + " " + runner.busy(),
         quickStart.id() + " failed Cancelled: a stop command came in. / " + quickStop.id() + " completed Already off. / false false");

      // sell and stop in the same tick: no walk to the vendor after the stop.
      game.phase = "FISH";
      game.did.clear();
      RemoteCommand quickSell = cmd(RemoteCommand.SELL, null);
      runner.accept(quickSell);
      check("stop in the same tick: the sell is pressed", game.queuedSell, true);
      RemoteCommand quickStop2 = cmd(RemoteCommand.STOP, null);
      runner.accept(quickStop2);
      check("stop in the same tick: the sell press is forgotten and it stops", game.queuedSell + " " + game.did + " " + told.last(),
         "false [sell, stop:Stopped from the dashboard] " + quickStop2.id() + " completed Stopped.");
      game.phase = "OFF";
      game.phase = "FISH";
      game.did.clear();
      RemoteCommand stop = cmd(RemoteCommand.STOP, null);
      runner.accept(stop);
      check("stop: stops with the dashboard's reason", told.last() + " / " + game.did, stop.id() + " completed Stopped. / [stop:Stopped from the dashboard]");
      game.retrying = true;
      RemoteCommand stopRetry = cmd(RemoteCommand.STOP, null);
      runner.accept(stopRetry);
      check("stop: also while about to start again", told.last(), stopRetry.id() + " completed Stopped.");

      // pause and resume.
      game.phase = "FISH";
      RemoteCommand pause = cmd(RemoteCommand.PAUSE, null);
      runner.accept(pause);
      check("pause: paused", told.last() + " " + game.paused, pause.id() + " completed Paused. true");
      RemoteCommand pause2 = cmd(RemoteCommand.PAUSE, null);
      runner.accept(pause2);
      check("pause: already paused", told.last(), pause2.id() + " completed Already paused.");
      RemoteCommand resume = cmd(RemoteCommand.RESUME, null);
      game.did.clear();
      runner.accept(resume);
      check("resume: presses Start", game.did, List.of("start"));
      game.phase = "FISH";
      game.paused = false;
      runner.tick();
      check("resume: running again", told.last(), resume.id() + " completed Running again.");
      game.phase = "OFF";
      RemoteCommand resumeNothing = cmd(RemoteCommand.RESUME, null);
      runner.accept(resumeNothing);
      check("resume: nothing paused", told.last(), resumeNothing.id() + " failed Nothing is paused. Use Start to switch autofishing on.");
      RemoteCommand pauseOff = cmd(RemoteCommand.PAUSE, null);
      runner.accept(pauseOff);
      check("pause: nothing to pause", told.last(), pauseOff.id() + " failed Autofishing is not running, so there is nothing to pause.");
      RemoteCommand stopPaused = cmd(RemoteCommand.STOP, null);
      game.paused = true;
      runner.accept(stopPaused);
      check("stop: ends a paused session", told.last() + " " + game.paused, stopPaused.id() + " completed Stopped. false");

      // restart.
      game.phase = "FISH";
      RemoteCommand restart = cmd(RemoteCommand.RESTART, null);
      runner.accept(restart);
      runner.tick();
      check("restart: waits while it starts over", runner.busy(), true);
      game.retrying = false;
      game.phase = "FIND_SHORE";
      runner.tick();
      check("restart: restarted", told.last(), restart.id() + " completed Restarted.");

      // sell.
      game.phase = "FISH";
      game.fish = 0;
      RemoteCommand noFish = cmd(RemoteCommand.SELL, null);
      runner.accept(noFish);
      check("sell: no fish", told.last(), noFish.id() + " failed No fish to sell.");
      game.fish = 21;
      game.phase = "MULTIPLIER";
      RemoteCommand busy = cmd(RemoteCommand.SELL, null);
      runner.accept(busy);
      check("sell: busy", told.last(), busy.id() + " failed Busy right now (Using multipliers). Try again when it is fishing.");
      game.phase = "TO_VENDOR";
      RemoteCommand selling = cmd(RemoteCommand.SELL, null);
      runner.accept(selling);
      check("sell: already selling", told.last(), selling.id() + " failed Already selling.");
      game.phase = "OFF";
      RemoteCommand sellOff = cmd(RemoteCommand.SELL, null);
      runner.accept(sellOff);
      check("sell: not running", told.last(), sellOff.id() + " failed Autofishing is not running. Start it first.");
      game.phase = "FISH";
      game.did.clear();
      RemoteCommand sell = cmd(RemoteCommand.SELL, null);
      runner.accept(sell);
      check("sell: presses the sell key", game.did, List.of("sell"));
      game.phase = "TO_VENDOR";
      runner.tick();
      game.phase = "DEPOSIT_FISH";
      runner.tick();
      check("sell: stays executing during the sale", runner.busy(), true);
      RemoteCommand second = cmd(RemoteCommand.SCREENSHOT, null);
      runner.accept(second);
      check("one at a time: a second command is refused", told.last(), second.id() + " failed Still busy with the previous command.");
      game.sales++;
      game.lastSale = 21;
      game.phase = "RETURN";
      runner.tick();
      check("sell: completed with the count", told.last(), sell.id() + " completed Sold 21 fish.");
      game.phase = "FISH";
      RemoteCommand sellStops = cmd(RemoteCommand.SELL, null);
      runner.accept(sellStops);
      game.phase = "TO_VENDOR";
      runner.tick();
      game.phase = "OFF";
      game.lastMessage = "Time to sell, but Captain Pinkfin is not in sight.";
      runner.tick();
      check("sell: a trip that stops fails with the reason", told.last(), sellStops.id() + " failed Selling stopped: Time to sell, but Captain Pinkfin is not in sight.");

      // stop ends a running command.
      game.phase = "FISH";
      RemoteCommand sell3 = cmd(RemoteCommand.SELL, null);
      runner.accept(sell3);
      RemoteCommand stop3 = cmd(RemoteCommand.STOP, null);
      runner.accept(stop3);
      check("stop: always taken, and answers for the running command", told.lines.subList(told.lines.size() - 3, told.lines.size()),
         List.of(stop3.id() + " executing", sell3.id() + " failed Cancelled: a stop command came in.", stop3.id() + " completed Stopped."));
      check("stop: nothing left running", runner.busy(), false);

      // return to the spot.
      game.phase = "FISH";
      RemoteCommand there = cmd(RemoteCommand.RETURN_TO_SPOT, null);
      runner.accept(there);
      check("return: already there", told.last(), there.id() + " completed Already at the fishing spot.");
      game.phase = "TO_VENDOR";
      game.returnProblem = "There is no known fishing spot to go back to.";
      RemoteCommand noSpot = cmd(RemoteCommand.RETURN_TO_SPOT, null);
      runner.accept(noSpot);
      check("return: no spot", told.last(), noSpot.id() + " failed There is no known fishing spot to go back to.");
      game.returnProblem = null;
      RemoteCommand back = cmd(RemoteCommand.RETURN_TO_SPOT, null);
      runner.accept(back);
      game.phase = "RETURN";
      runner.tick();
      check("return: executing on the way", runner.busy(), true);
      game.phase = "FISH";
      runner.tick();
      check("return: completed when fishing again", told.last(), back.id() + " completed Back at the fishing spot, fishing again.");

      // screenshot.
      RemoteCommand shot = cmd(RemoteCommand.SCREENSHOT, null);
      runner.accept(shot);
      check("screenshot: capture asked for with the command's id", game.did.get(game.did.size() - 1), "screenshot:" + shot.id());
      runner.screenshotDone("someone-else", true, "x");
      check("screenshot: another id is ignored", runner.busy(), true);
      runner.screenshotDone(shot.id(), true, "5f0c7d1e-0000-4000-8000-000000000001");
      check("screenshot: completed with the id", told.last(), shot.id() + " completed Screenshot uploaded (5f0c7d1e-0000-4000-8000-000000000001).");
      game.shotProblem = "The World Autofish settings screen is open in the game; no screenshot is taken while it is.";
      RemoteCommand shotRefused = cmd(RemoteCommand.SCREENSHOT, null);
      runner.accept(shotRefused);
      check("screenshot: refused with the reason", told.last(), shotRefused.id() + " failed " + game.shotProblem);
      game.shotProblem = null;
      RemoteCommand shotFails = cmd(RemoteCommand.SCREENSHOT, null);
      runner.accept(shotFails);
      runner.screenshotDone(shotFails.id(), false, "The upload failed after 3 attempts. The backend cannot be reached.");
      check("screenshot: a failed upload fails", told.last(), shotFails.id() + " failed The upload failed after 3 attempts. The backend cannot be reached.");
      RemoteCommand shotSlow = cmd(RemoteCommand.SCREENSHOT, null);
      runner.accept(shotSlow);
      game.now += CommandRunner.SCREENSHOT_TIMEOUT_MS + 1L;
      runner.tick();
      check("screenshot: too slow fails", told.last(), shotSlow.id() + " failed The screenshot took too long to capture and upload.");

      // the rest.
      RemoteCommand reset = cmd(RemoteCommand.RESET_SESSION, null);
      runner.accept(reset);
      check("reset session", told.last(), reset.id() + " completed Session statistics reset.");
      RemoteCommand shotsOn = cmd(RemoteCommand.SET_AUTO_SCREENSHOTS, "{\"enabled\":true,\"intervalSec\":300}");
      runner.accept(shotsOn);
      check("auto screenshots: on with an interval", game.did.get(game.did.size() - 1) + " " + told.last(), "shots:true:300 " + shotsOn.id() + " completed on");
      RemoteCommand shotsOff = cmd(RemoteCommand.SET_AUTO_SCREENSHOTS, "{\"enabled\":false}");
      runner.accept(shotsOff);
      check("auto screenshots: off", game.did.get(game.did.size() - 1), "shots:false:null");
      for (String bad : new String[] {"{}", "{\"enabled\":\"yes\"}", "{\"enabled\":true,\"intervalSec\":5}", "{\"enabled\":true,\"intervalSec\":99999}",
         "{\"enabled\":true,\"intervalSec\":300.5}", "{\"enabled\":true,\"intervalSec\":\"300\"}"}) {
         RemoteCommand wrong = cmd(RemoteCommand.SET_AUTO_SCREENSHOTS, bad);
         runner.accept(wrong);
         check("auto screenshots: refused " + bad, told.last().startsWith(wrong.id() + " failed"), true);
      }
      RemoteCommand chat = cmd(RemoteCommand.CHAT, "{\"text\":\"hello there\"}");
      runner.accept(chat);
      check("chat: sent through the client's chat", game.did.get(game.did.size() - 1) + " / " + told.last(), "chat:hello there / " + chat.id() + " completed Sent.");
      RemoteCommand command = cmd(RemoteCommand.COMMAND, "{\"text\":\"fishing now\"}");
      runner.accept(command);
      check("command: sent without a slash", game.did.get(game.did.size() - 1) + " / " + told.last(), "command:fishing now / " + command.id() + " completed Sent /fishing.");
      int before = game.did.size();
      for (String[] bad : new String[][] {{RemoteCommand.CHAT, "{\"text\":\"/op me\"}"}, {RemoteCommand.CHAT, "{\"text\":\"\"}"},
         {RemoteCommand.CHAT, "{\"text\":\"a\\nb\"}"}, {RemoteCommand.COMMAND, "{\"text\":\"/fishing\"}"},
         {RemoteCommand.CHAT, "{\"text\":\"" + "x".repeat(257) + "\"}"}, {RemoteCommand.CHAT, "{}"}, {RemoteCommand.COMMAND, "{\"text\":\"say \\u0007\"}"}}) {
         RemoteCommand wrong = cmd(bad[0], bad[1]);
         runner.accept(wrong);
         check("text checked again in the mod: " + bad[0] + " " + (bad[1].length() > 40 ? bad[1].substring(0, 40) + "..." : bad[1]),
            told.last().startsWith(wrong.id() + " failed"), true);
      }
      check("text checked again: nothing was sent", game.did.size(), before);
      RemoteCommand unknown = new RemoteCommand("u1", 999, "run_code", new JsonObject(), 0L, Long.MAX_VALUE);
      runner.accept(unknown);
      check("unknown command type", told.last(), "u1 failed This version of the mod does not know that command.");

      // leaving the world ends a running command.
      game.phase = "FISH";
      RemoteCommand leaving = cmd(RemoteCommand.SELL, null);
      runner.accept(leaving);
      game.world = false;
      runner.tick();
      check("a running command fails when the world is left", told.last(), leaving.id() + " failed Minecraft left the world before this was done.");
      game.world = true;
   }

   // ---------------------------------------------------------------- Language file

   static void lang() throws Exception {
      JsonObject lang = JsonParser.parseString(Files.readString(src().resolve("assets/world_autofish/lang/en_us.json"), StandardCharsets.UTF_8)).getAsJsonObject();
      Pattern key = Pattern.compile("\"((?:key\\.)?world_autofish\\.[a-z_]+\\.[A-Za-z_.]*)\"");
      List<String> missing = new ArrayList<>();
      List<String> used = new ArrayList<>();
      try (Stream<Path> files = Files.list(src().resolve("io/github/worldautofish"))) {
         for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
            Matcher m = key.matcher(Files.readString(file, StandardCharsets.UTF_8));
            while (m.find()) {
               used.add(m.group(1));
            }
         }
      }
      for (String k : used) {
         List<String> full = new ArrayList<>();
         if (k.endsWith(".")) {
            // A prefix: every value it is used with.
            List<String> ends = switch (k) {
               case "world_autofish.status." -> List.of("fishing", "selling", "walking", "returning", "busy", "paused", "retrying", "error", "off", "mining");
               case "world_autofish.connection." -> List.of("connected", "connecting", "offline", "revoked", "unpaired", "disabled");
               case "world_autofish.hud_line." -> HudConfig.LINES;
               default -> List.of();
            };
            ends.forEach(e -> full.add(k + e));
         } else {
            full.add(k);
         }
         for (String f : full) {
            if (!lang.has(f)) {
               missing.add(f);
            }
         }
      }
      check("lang: every translation key the code uses is in en_us.json", missing, List.of());
      check("lang: keys found in the code", used.size() > 40, true);
      check("defaults: screenshots every 20 minutes", CloudSettings.DEFAULTS.screenshotIntervalSec() + " " + CloudSettings.DEFAULTS.autoScreenshots(), "1200 true");
   }
}
