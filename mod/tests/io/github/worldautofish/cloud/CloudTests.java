package io.github.worldautofish.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Tests of the cloud package, run outside the game: {@code java ...cloud.CloudTests}. Prints a
 * PASS or FAIL line per check, then "ALL PASSED" or the number of failures (exit code 1).
 *
 * <p>The link is tested against a stand-in backend in this file: a small HTTP and WebSocket
 * server on 127.0.0.1 (enough of RFC 6455 for text frames, ping, pong and close).
 */
public class CloudTests {
   static int fails;
   static int checks;
   static Path work;
   static final String TOKEN = "tok_Zx9Qm3Lw7Rt2Vb8Nc5Hd1Kf6Jg4Ps0Ya9Ue3Ic7Ob2";
   static final List<String> LOG = Collections.synchronizedList(new ArrayList<>());

   static void check(String what, Object got, Object want) {
      boolean ok = java.util.Objects.equals(got, want);
      checks++;
      if (!ok) {
         fails++;
      }
      System.out.println((ok ? "PASS " : "FAIL ") + what + " -> " + got + (ok ? "" : " (wanted " + want + ")"));
   }

   static void yes(String what, boolean ok) {
      check(what, ok, true);
   }

   static BigDecimal bd(String text) {
      return Amounts.normal(new BigDecimal(text));
   }

   static String plain(BigDecimal value) {
      return Amounts.plain(value);
   }

   static Path dir(String name) throws IOException {
      Path dir = work.resolve(name);
      Files.createDirectories(dir);
      return dir;
   }

   static boolean eventually(BooleanSupplier condition, long timeoutMs) {
      long end = System.nanoTime() + timeoutMs * 1_000_000L;
      while (System.nanoTime() < end) {
         if (condition.getAsBoolean()) {
            return true;
         }
         pause(10L);
      }
      return condition.getAsBoolean();
   }

   static void pause(long ms) {
      try {
         Thread.sleep(ms);
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
      }
   }

   public static void main(String[] args) throws Exception {
      String given = System.getProperty("cloudtests.dir");
      work = given != null ? Path.of(given) : Files.createTempDirectory("cloudtests");
      Files.createDirectories(work);
      CloudLog.setSink((level, message) -> LOG.add(level + " " + message));
      Thread watchdog = new Thread(() -> {
         pause(240_000L);
         System.out.println("FAIL the tests did not finish in four minutes");
         Runtime.getRuntime().halt(2);
      }, "watchdog");
      watchdog.setDaemon(true);
      watchdog.start();

      amounts();
      scoreboard();
      chatLines();
      tracker();
      eventBuffer();
      configAndHelpers();
      linkMainScenario();
      linkResendAndReconnect();
      linkRevoked();
      linkUnreachableAndDisabled();
      linkStubbornFrames();
      secrets();

      System.out.println(fails == 0 ? "ALL PASSED (" + checks + " checks)" : fails + " FAILED of " + checks + " checks");
      System.exit(fails == 0 ? 0 : 1);
   }

   // ---------------------------------------------------------------- Amounts

   static void amounts() {
      check("amount: dollars with commas and cents", Amounts.parse("$1,234,567.89"), bd("1234567.89"));
      check("amount: plain digits", Amounts.parse("1505246845"), bd("1505246845"));
      check("amount: 15.84M", Amounts.parse("15.84M"), bd("15840000"));
      check("amount: 248.5K", Amounts.parse("248.5K"), bd("248500"));
      check("amount: 489.55B", Amounts.parse("489.55B"), bd("489550000000"));
      check("amount: 50T", Amounts.parse("50T"), bd("50000000000000"));
      check("amount: 1.2Q", Amounts.parse("1.2Q"), bd("1200000000000000"));
      check("amount: 3.4Qa", Amounts.parse("3.4Qa"), bd("3400000000000000"));
      check("amount: Qi", Amounts.parse("2Qi"), new BigDecimal("2e18").setScale(0));
      check("amount: Sx", Amounts.parse("1.5Sx"), new BigDecimal("1.5e21").setScale(0));
      check("amount: Sp", Amounts.parse("7Sp"), new BigDecimal("7e24").setScale(0));
      check("amount: Oc", Amounts.parse("7Oc"), new BigDecimal("7e27").setScale(0));
      check("amount: No", Amounts.parse("7No"), new BigDecimal("7e30").setScale(0));
      check("amount: Dc", Amounts.parse("7Dc"), new BigDecimal("7e33").setScale(0));
      check("amount: lower case suffix", Amounts.parse("15.84m"), bd("15840000"));
      check("amount: upper case QA", Amounts.parse("3.4QA"), bd("3400000000000000"));
      check("amount: lower case dc", Amounts.parse("1dc"), new BigDecimal("1e33").setScale(0));
      check("amount: space before the suffix", Amounts.parse("248.5 K"), bd("248500"));
      check("amount: currency sign and suffix", Amounts.parse("$489.55B"), bd("489550000000"));
      check("amount: currency sign, space", Amounts.parse("$ 5"), bd("5"));
      check("amount: euro sign", Amounts.parse("€12.50"), bd("12.5"));
      check("amount: leading plus", Amounts.parse("+$1,078,158,392"), bd("1078158392"));
      check("amount: colour codes", Amounts.parse("§a$§f15.84§lM§r"), bd("15840000"));
      check("amount: hex colour form", Amounts.parse("§x§f§f§0§0§a§a$2.5B"), bd("2500000000"));
      check("amount: icons around it", Amounts.parse("⛃ 1,284 ✦"), bd("1284"));
      check("amount: styled digits", Amounts.parse("𝟴.5K"), bd("8500"));
      check("amount: zero", Amounts.parse("0"), BigDecimal.ZERO);
      check("amount: trailing zeros", plain(Amounts.parse("1.50K")), "1500");
      check("amount: decimal string for the protocol", plain(new BigDecimal("489550000000.50")), "489550000000.5");
      for (String bad : new String[] {
         "", " ", "-", "Loading...", "1.2.3", "12abc", "abc", "1,23", "12,5", "$", "K", "1.2X", "-5", "1..2", "1 2", "12:34", "5%", "1e5",
         "1.5 KK", "1,2345", ".5", "5.", "$-5", "1.5 M M", "§a", "N/A", "15.84M/h", "x2"}) {
         check("not an amount: \"" + bad + "\"", Amounts.parse(bad), null);
      }
      check("not an amount: null", Amounts.parse(null), null);

      check("clean strips codes and joins spaces", Amounts.clean("§6§lMoney  Made:​ §a$5§"), "Money Made: $5");
      check("clean turns small capitals into capitals", Amounts.clean("ᴍᴏɴᴇʏ"), "MONEY");
      check("find: numbers inside a line", Amounts.find("Money: $1,500 Tokens: 20 Time: 12:34 Inv: 23/36 x2 5%").stream().map(f -> plain(f.value())).toList(), List.of("1500", "20"));
      check("find: suffix is not eaten from the next word", plain(Amounts.find("500 Tokens").get(0).value()), "500");
      check("find: a currency sign is noticed", Amounts.find("Bal $5K").get(0).currency(), true);

      check("HUD: millions", Amounts.money(bd("15840000")), "$15.84M");
      check("HUD: thousands", Amounts.compact(bd("248500")), "248.5K");
      check("HUD: small number with a comma", Amounts.compact(bd("1284")), "1,284");
      check("HUD: zero", Amounts.compact(BigDecimal.ZERO), "0");
      check("HUD: just under ten thousand", Amounts.compact(bd("9999")), "9,999");
      check("HUD: ten thousand", Amounts.compact(bd("10000")), "10K");
      check("HUD: cut off, never rounded up", Amounts.compact(bd("999999")), "999.99K");
      check("HUD: billions", Amounts.money(bd("489550000000")), "$489.55B");
      check("HUD: trillions", Amounts.compact(bd("50000000000000")), "50T");
      check("HUD: quadrillions", Amounts.compact(bd("1200000000000000")), "1.2Qa");
      check("HUD: decillions", Amounts.compact(new BigDecimal("1e33")), "1Dc");
      check("HUD: beyond the last suffix", Amounts.compact(new BigDecimal("1.5e36")), "1,500Dc");
      check("HUD: small decimals", Amounts.compact(bd("12.345")), "12.34");
      check("HUD: nothing known", Amounts.compact(null), "-");
      check("HUD: what it writes can be read back", Amounts.parse(Amounts.money(bd("15840000"))), bd("15840000"));
      check("duration", Amounts.duration(9258L), "02h 34m 18s");
      check("duration zero", Amounts.duration(0L), "00h 00m 00s");
      check("duration over 99 hours", Amounts.duration(360_005L), "100h 00m 05s");
   }

   // ---------------------------------------------------------------- Scoreboard

   static void scoreboard() {
      ScoreboardLines.Reading r = ScoreboardLines.read("§d§lPINK PRISON", List.of(
         "§7§m----------", "§fRank: §bVIP", "§fMoney Made: §a$15.84M", "§fTokens: §e248.5K",
         "§fMulti: §6x2.5", "§fOnline: §a132", "§7play.example.net"), "", "");
      check("sidebar 1: title", r.title(), "PINK PRISON");
      check("sidebar 1: money", r.money(), bd("15840000"));
      check("sidebar 1: money line", r.moneyLine(), "Money Made: $15.84M");
      check("sidebar 1: tokens", r.tokens(), bd("248500"));
      check("sidebar 1: token line", r.tokenLine(), "Tokens: 248.5K");
      check("sidebar 1: cleaned lines", r.lines().get(1), "Rank: VIP");
      JsonObject json = r.toJson("scoreboard");
      check("sidebar 1: state json", Json.string(json, "money") + " " + Json.string(json, "tokens") + " " + Json.string(json, "source") + " " + json.getAsJsonArray("lines").size(),
         "15840000 248500 scoreboard 7");

      r = ScoreboardLines.read("Fishing", List.of(
         "§6§lMONEY MADE", "§f$1,505,246,845", "", "§b§lTOKENS", "§f82,172", "§7Island", "§fSakura Island"), null, null);
      check("sidebar 2: value on the next line", r.money(), bd("1505246845"));
      check("sidebar 2: label and value are shown together", r.moneyLine(), "MONEY MADE $1,505,246,845");
      check("sidebar 2: tokens on the next line", r.tokens(), bd("82172"));
      check("sidebar 2: token line", r.tokenLine(), "TOKENS 82,172");

      r = ScoreboardLines.read("x", List.of("Balance: $2.5B", "Money Made: $300K", "Token Multiplier: x3", "Tokens: 1,024", "Level: 12", "Time: 12:34"), "", "");
      check("sidebar 3: money made beats the balance", r.money(), bd("300000"));
      check("sidebar 3: the multiplier is not the token count", r.tokens(), bd("1024"));

      r = ScoreboardLines.read("x", List.of("Balance: $2.5B", "Gems: 40", "Level 7", "Online: 12"), "", "");
      check("sidebar 4: a currency sign is enough", r.money(), bd("2500000000"));
      check("sidebar 4: its line", r.moneyLine(), "Balance: $2.5B");
      check("sidebar 4: no token line", r.tokenLine(), null);
      check("sidebar 4: no tokens", r.tokens(), null);

      r = ScoreboardLines.read("x", List.of("Coins » 12.5M", "Shards » 300", "Money Made: $5"), "coins", "§bSHARDS");
      check("sidebar 5: custom money label", r.money(), bd("12500000"));
      check("sidebar 5: custom token label, case and codes ignored", r.tokens(), bd("300"));
      check("sidebar 5: the labelled line is reported", r.moneyLine(), "Coins » 12.5M");
      r = ScoreboardLines.read("x", List.of("Coins » 12.5M", "Money Made: $5"), "gold", "");
      check("sidebar 5: a label that matches nothing gives nothing", r.money(), null);
      check("sidebar 5: and no line", r.moneyLine(), null);

      r = ScoreboardLines.read("x", List.of("Money Made: Loading...", "Balance: $500", "Tokens: -"), "", "");
      check("sidebar 6: a loading line gives no value", r.money(), null);
      check("sidebar 6: and no other line stands in", r.moneyLine(), "Money Made: Loading...");
      check("sidebar 6: tokens without a number", r.tokens(), null);
      check("sidebar 6: token line still reported", r.tokenLine(), "Tokens: -");

      r = ScoreboardLines.read("x", List.of("Kills: 5", "Deaths: 2", "Online: 10", "Time: 5m"), "", "");
      check("sidebar 7: no matching line, money", r.money(), null);
      check("sidebar 7: no matching line, tokens", r.tokens(), null);
      check("sidebar 7: no lines chosen", r.moneyLine() == null && r.tokenLine() == null, true);

      r = ScoreboardLines.read("x", List.of(
         "§x§f§f§5§5§f§fᴍᴏɴᴇʏ ᴍᴀᴅᴇ: §f$1.2Q", "ᴛᴏᴋᴇɴꜱ: 3.4Qa"), "", "");
      check("sidebar 8: small capitals and hex colours, money", r.money(), bd("1200000000000000"));
      check("sidebar 8: small capitals, tokens", r.tokens(), bd("3400000000000000"));

      r = ScoreboardLines.read("x", List.of("Money Made", "Tokens: 5"), "", "");
      check("sidebar 9: the next label's number is not taken", r.money(), null);
      check("sidebar 9: tokens still read", r.tokens(), bd("5"));

      r = ScoreboardLines.read("x", List.of("Tokens Earned: 77", "Money Earned: 1,000"), "", "");
      check("sidebar 10: 'tokens earned' is not money", r.money(), bd("1000"));
      check("sidebar 10: tokens", r.tokens(), bd("77"));

      r = ScoreboardLines.read(null, null, null, null);
      check("sidebar: nothing at all", r.lines().size() + " " + r.money() + " " + r.tokens() + " [" + r.title() + "]", "0 null null []");
   }

   // ---------------------------------------------------------------- Chat lines

   static void chatLines() {
      check("chat: a catch", ChatLines.parse("You caught a Golden Koi!"), new ChatLines.Caught("a Golden Koi"));
      check("chat: a catch with colours", ChatLines.parse("§aYou caught §6§lLegendary Tuna§a!"), new ChatLines.Caught("Legendary Tuna"));
      check("chat: sold with tokens", ChatLines.parse("Sold 21 fish for $276.97B + 11.04K tokens."),
         new ChatLines.Sold(21L, bd("276970000000"), bd("11040")));
      check("chat: sold without tokens", ChatLines.parse("Sold 1,204 fish for $1,078,158,392."), new ChatLines.Sold(1204L, bd("1078158392"), null));
      check("chat: sold with cents", ChatLines.parse("§aSold 3 fish for $12.50 + 1 token."), new ChatLines.Sold(3L, bd("12.5"), bd("1")));
      check("chat: money gained", ChatLines.parse("+$1,078,158,392"), new ChatLines.MoneyGained(bd("1078158392")));
      check("chat: money gained, coloured", ChatLines.parse("§a§l+$15.84M"), new ChatLines.MoneyGained(bd("15840000")));
      check("chat: tokens gained", ChatLines.parse("+82,172 TOKENS"), new ChatLines.TokensGained(bd("82172")));
      check("chat: tokens gained, coloured", ChatLines.parse("§6+82,172 §eTOKENS"), new ChatLines.TokensGained(bd("82172")));
      check("chat: trawler haul", ChatLines.parse("TRAWLER! Your net dragged up 3 catches!"), new ChatLines.Trawler(3L));
      check("chat: trawler haul, coloured, one catch", ChatLines.parse("§b§lTRAWLER! §7Your net dragged up §f1 §7catch."), new ChatLines.Trawler(1L));
      check("chat: trawler haul, no end mark", ChatLines.parse("TRAWLER! Your net dragged up 12 catches"), new ChatLines.Trawler(12L));
      check("chat: trawler of nothing is no catch", ChatLines.parse("TRAWLER! Your net dragged up 0 catches!"), null);
      check("chat: a player quoting a trawler", ChatLines.parse("[VIP] Alex » TRAWLER! Your net dragged up 3 catches!"), null);
      check("chat: inventory full", ChatLines.parse("Your inventory was full, so your catch dropped at your feet."), new ChatLines.InventoryFull());
      check("chat: docked", ChatLines.parse("Captain Pinkfin has docked at Sakura Island! The ship sails again in 10 minutes."),
         new ChatLines.IslandChanged("Sakura Island", true));
      check("chat: docked, short", ChatLines.parse("§dCaptain Pinkfin has docked at The Void!"), new ChatLines.IslandChanged("The Void", true));
      check("chat: sailed on", ChatLines.parse("While you were away, the ship sailed on to Coral Reef."), new ChatLines.IslandChanged("Coral Reef", false));
      for (String other : new String[] {
         "[100Z] ROSE name » +$5", "[100Z] ROSE name » +82,172 TOKENS", "<Steve> You caught a fish!", "Steve: Sold 5 fish for $5 + 5 tokens.",
         "[100Z] ROSE name » Captain Pinkfin has docked at Hell!", "[VIP] Alex » While you were away, the ship sailed on to Nowhere.",
         "Alex » Your inventory was full, so your catch dropped at your feet.", "+$abc", "+5 apples", "You caught", "Sold many fish for $5.",
         "+$5 lol", "+$1.2.3", "+ TOKENS", "Sold 5 fish for 5 dollars.", "You sold 21 fish for $5.", "i got +$5", "", "hello"}) {
         check("chat: not a server line: \"" + other + "\"", ChatLines.parse(other), null);
      }
      check("chat: null", ChatLines.parse(null), null);
   }

   // ---------------------------------------------------------------- Profit tracker

   /** Collects what a tracker reports. */
   static final class Heard implements ProfitTracker.Listener {
      final List<ProfitTracker.Sample> samples = new ArrayList<>();
      final List<ProfitTracker.SessionRecord> sessions = new ArrayList<>();
      final List<ProfitTracker.Activity> activities = new ArrayList<>();

      @Override
      public void sample(ProfitTracker.Sample sample) {
         this.samples.add(sample);
      }

      @Override
      public void session(ProfitTracker.SessionRecord record) {
         this.sessions.add(record);
      }

      @Override
      public void activity(ProfitTracker.Activity activity) {
         this.activities.add(activity);
      }

      long count(String kind) {
         return this.activities.stream().filter(a -> a.kind().equals(kind)).count();
      }
   }

   static final long T0 = 1_800_000_000_000L;
   static long clock;

   /** Feeds the same reading twice, a second apart, as the game does. */
   static void read(ProfitTracker tracker, String money, String tokens) {
      for (int i = 0; i < 2; i++) {
         clock += 1000L;
         tracker.reading(clock, money == null ? null : new BigDecimal(money), tokens == null ? null : new BigDecimal(tokens));
      }
   }

   /** Feeds the same reading twice with the scoreboard line it came from. */
   static void readLines(ProfitTracker tracker, String money, String line) {
      for (int i = 0; i < 2; i++) {
         clock += 1000L;
         tracker.reading(clock, new BigDecimal(money), null, line, null);
      }
   }

   static ProfitTracker fresh(String name, Heard heard) throws IOException {
      clock = T0;
      ProfitTracker tracker = ProfitTracker.open(dir("tracker").resolve(name + ".json"), clock);
      tracker.setListener(heard);
      return tracker;
   }

   static void tracker() throws Exception {
      Heard heard = new Heard();
      ProfitTracker t = fresh("increase", heard);
      read(t, "100", null);
      read(t, "150", null);
      read(t, "400", null);
      check("tracker: plain increases add the differences", plain(t.totals().money()), "300");
      check("tracker: plain increases report nothing odd", heard.activities.size(), 0);

      heard = new Heard();
      t = fresh("owner", heard);
      t.startSession(clock);
      read(t, "0", null);
      read(t, "500000", null);
      read(t, "800000", null);
      clock += 1000L;
      t.islandChanged(clock);
      read(t, "0", null);
      read(t, "200000", null);
      read(t, "400000", null);
      check("tracker: the owner's example gives 1,200,000", plain(t.totals().money()), "1200000");
      check("tracker: the session has it too", plain(t.session(clock).money()), "1200000");
      check("tracker: one reset reported", heard.count("scoreboard_reset"), 1L);
      check("tracker: nothing ambiguous", heard.count("ambiguous_reading"), 0L);
      check("tracker: one island switch", t.session(clock).islandSwitches(), 1);

      heard = new Heard();
      t = fresh("resetAboveZero", heard);
      read(t, "0", null);
      read(t, "800000", null);
      clock += 5000L;
      t.islandChanged(clock);
      read(t, "150000", null);
      check("tracker: after a reset the first value counts as earned", plain(t.totals().money()), "950000");
      check("tracker: the reset says what was added", Json.string(heard.activities.get(0).extra(), "added"), "150000");
      read(t, "100000", null);
      check("tracker: one island change confirms one reset only", plain(t.totals().money()), "950000");
      check("tracker: the second drop is ambiguous", heard.count("ambiguous_reading"), 1L);

      heard = new Heard();
      t = fresh("ambiguous", heard);
      read(t, "0", null);
      read(t, "800000", null);
      read(t, "300000", null);
      check("tracker: a decrease without island change adds nothing", plain(t.totals().money()), "800000");
      check("tracker: it is reported as ambiguous", heard.count("ambiguous_reading"), 1L);
      ProfitTracker.Activity ambiguous = heard.activities.get(0);
      check("tracker: with both values", Json.string(ambiguous.extra(), "what") + " " + Json.string(ambiguous.extra(), "from") + " " + Json.string(ambiguous.extra(), "to"), "money 800000 300000");
      check("tracker: as a warning", ambiguous.level(), "warn");
      check("tracker: the activity event's json", Json.string(ambiguous.toJson(), "kind") + " " + (Json.string(ambiguous.toJson(), "text") != null), "ambiguous_reading true");
      read(t, "350000", null);
      check("tracker: counting goes on from the new value", plain(t.totals().money()), "850000");
      check("tracker: no reset was invented", heard.count("scoreboard_reset"), 0L);

      heard = new Heard();
      t = fresh("islandAfterDrop", heard);
      read(t, "0", null);
      read(t, "800000", null);
      read(t, "120000", null);
      check("tracker: the drop first counts as ambiguous", heard.count("ambiguous_reading") + " " + plain(t.totals().money()), "1 800000");
      read(t, "130000", null);
      clock += 5000L;
      t.islandChanged(clock);
      check("tracker: the island signal just after the drop makes it a reset", plain(t.totals().money()), "930000");
      check("tracker: and reports the reset", heard.count("scoreboard_reset"), 1L);
      clock += 1000L;
      t.islandChanged(clock);
      check("tracker: a second signal adds nothing more", plain(t.totals().money()), "930000");

      heard = new Heard();
      t = fresh("islandTooLate", heard);
      read(t, "0", null);
      read(t, "800000", null);
      read(t, "120000", null);
      clock += ProfitTracker.ISLAND_AFTER_DROP_MS + 1000L;
      t.islandChanged(clock);
      check("tracker: an island change long after the drop does not turn it into a reset", plain(t.totals().money()), "800000");

      heard = new Heard();
      t = fresh("dropLongAfterIsland", heard);
      read(t, "0", null);
      read(t, "800000", null);
      clock += 1000L;
      t.islandChanged(clock);
      clock += ProfitTracker.RESET_AFTER_ISLAND_MS + 1000L;
      read(t, "100000", null);
      check("tracker: a decrease long after an island change is ambiguous", plain(t.totals().money()) + " " + heard.count("ambiguous_reading"), "800000 1");

      heard = new Heard();
      t = fresh("tokens", heard);
      read(t, "100", "50");
      read(t, "200", "80");
      check("tracker: tokens are counted on their own", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "100 30");
      clock += 1000L;
      t.islandChanged(clock);
      read(t, "250", "0");
      read(t, "250", "40");
      check("tracker: tokens reset while money goes on", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "150 70");
      check("tracker: the reset names tokens", heard.activities.stream().map(a -> a.kind() + ":" + Json.string(a.extra(), "what")).toList(), List.of("scoreboard_reset:tokens"));
      clock += ProfitTracker.RESET_AFTER_ISLAND_MS + 1000L;
      read(t, "100", "45");
      check("tracker: money ambiguous, tokens still counted", plain(t.totals().money()) + " " + plain(t.totals().tokens()) + " " + heard.count("ambiguous_reading"), "150 75 1");
      check("tracker: the ambiguous report names money", Json.string(heard.activities.get(1).extra(), "what"), "money");

      heard = new Heard();
      t = fresh("missing", heard);
      read(t, "100", "10");
      read(t, null, null);
      read(t, null, "15");
      read(t, "150", null);
      check("tracker: missing values change nothing and keep the baseline", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "50 5");
      check("tracker: the last readings are kept", plain(t.lastMoneyReading()) + " " + plain(t.lastTokenReading()), "150 15");
      check("tracker: nothing reported for missing values", heard.activities.size(), 0);

      heard = new Heard();
      t = fresh("halfUpdated", heard);
      read(t, "0", null);
      read(t, "800000", null);
      clock += 1000L;
      t.reading(clock, new BigDecimal("8"), null);
      read(t, "800000", null);
      clock += 1000L;
      t.reading(clock, new BigDecimal("80000000"), null);
      read(t, "900000", null);
      check("tracker: a value seen only once is never used", plain(t.totals().money()), "900000");
      check("tracker: and causes no report", heard.activities.size(), 0);
      clock += 1000L;
      t.reading(clock, new BigDecimal("950000"), null);
      check("tracker: one reading is not enough", plain(t.totals().money()), "900000");
      clock += 1000L;
      t.reading(clock, new BigDecimal("950000"), null);
      check("tracker: the second identical reading counts", plain(t.totals().money()), "950000");

      // Another scoreboard line (the whole balance where fish are sold) is not counted as earned.
      heard = new Heard();
      t = fresh("otherLine", heard);
      t.startSession(clock);
      readLines(t, "800000", "Money made: $800K");
      readLines(t, "850000", "Money made: $850K");
      check("tracker: money made counts", plain(t.totals().money()), "50000");
      readLines(t, "500000000000000", "Balance: $500T");
      check("tracker: switching to the balance line adds nothing", plain(t.totals().money()), "50000");
      check("tracker: and says the line changed", heard.count("source_changed"), 1L);
      readLines(t, "500000002000000", "Balance: $500.000002T");
      check("tracker: a sale seen on the balance line counts", plain(t.totals().money()), "2050000");
      clock += 1000L;
      t.islandChanged(clock);
      readLines(t, "852000", "Money made: $852K");
      check("tracker: back to money made adds nothing (not the whole balance)", plain(t.totals().money()), "2050000");
      readLines(t, "900000", "Money made: $900K");
      check("tracker: and counts on from there", plain(t.totals().money()) + " " + plain(t.session(clock).money()), "2098000 2098000");
      check("tracker: no reset invented on the way back", heard.count("scoreboard_reset"), 0L);
      check("tracker: line words leave the number out", ProfitTracker.lineWords("§6Money Made: §a$1.25M"), "money made");
      check("tracker: line words with a word suffix", ProfitTracker.lineWords("Balance 3 trillion"), "balance");
      check("tracker: the same line with another number has the same words",
         ProfitTracker.lineWords("Money made: 12Qa").equals(ProfitTracker.lineWords("Money made: $900")), true);

      heard = new Heard();
      t = fresh("startingBalance", heard);
      read(t, "5000000", "70000");
      check("tracker: a starting balance is not profit", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "0 0");
      read(t, "5000100", "70001");
      check("tracker: only what comes after it", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "100 1");

      heard = new Heard();
      t = fresh("freshConnection", heard);
      read(t, "100", null);
      read(t, "200", null);
      t.freshConnection(clock);
      read(t, "5000", null);
      check("tracker: after a fresh connection the first reading is only a baseline", plain(t.totals().money()), "100");
      read(t, "5100", null);
      check("tracker: then differences count again", plain(t.totals().money()), "200");
      t.disconnected(clock);
      t.freshConnection(clock);
      read(t, "50", null);
      check("tracker: a lower value after reconnecting is neither profit nor ambiguous", plain(t.totals().money()) + " " + heard.activities.size(), "200 0");
      t.disconnected(clock);
      read(t, "9999", null);
      check("tracker: after a disconnect the next reading is a baseline too", plain(t.totals().money()), "200");

      // Restart: save, load, carry on.
      heard = new Heard();
      t = fresh("restart", heard);
      Path restartFile = dir("tracker").resolve("restart.json");
      t.startSession(clock);
      read(t, "0", "0");
      read(t, "800000", "500");
      t.caught(clock, 12);
      t.sold(clock, 9);
      t.endSession(clock, "Stopped in game");
      t.flush(clock);
      String id = t.trackerId();
      ProfitTracker again = ProfitTracker.open(restartFile, clock + 60_000L);
      Heard heardAgain = new Heard();
      again.setListener(heardAgain);
      check("tracker: after a restart the tracker id is the same", again.trackerId(), id);
      check("tracker: after a restart the totals are back", plain(again.totals().money()) + " " + plain(again.totals().tokens()) + " " + again.totals().fish() + " " + again.totals().sold() + " " + again.totals().sessions(), "800000 500 12 9 1");
      check("tracker: the last readings are restored", plain(again.lastMoneyReading()), "800000");
      clock += 60_000L;
      read(again, "800000", "500");
      check("tracker: the same scoreboard after a restart adds nothing", plain(again.totals().money()) + " " + plain(again.totals().tokens()), "800000 500");
      read(again, "900000", "600");
      check("tracker: and counting carries on", plain(again.totals().money()) + " " + plain(again.totals().tokens()), "900000 600");
      check("tracker: a clean restart reports no crash", heardAgain.sessions.size(), 0);
      check("tracker: the last session is remembered", again.lastSession(clock).endReason(), "Stopped in game");
      heard = new Heard();
      ProfitTracker higher = ProfitTracker.open(restartFile, clock);
      higher.setListener(heard);
      read(higher, "5000000", "600");
      check("tracker: a higher scoreboard after a restart is a baseline, not earnings", plain(higher.totals().money()), "800000");

      // A session left open by a crash.
      heard = new Heard();
      t = fresh("crash", heard);
      Path crashFile = dir("tracker").resolve("crash.json");
      String sessionId = t.startSession(clock);
      read(t, "0", null);
      read(t, "700", null);
      for (int i = 0; i < 25; i++) {
         clock += 1000L;
         t.tick(clock, true);
      }
      // Saved at the start, then every 10 s while the ticks ran (they ended 29 s after the start).
      long lastSave = T0 + 20_000L;
      ProfitTracker afterCrash = ProfitTracker.open(crashFile, clock + 3_600_000L);
      Heard heardCrash = new Heard();
      afterCrash.setListener(heardCrash);
      check("tracker: a session left open is closed at the next start", afterCrash.sessionOpen(), false);
      check("tracker: and reported once the listener is there", heardCrash.sessions.size(), 1);
      ProfitTracker.SessionRecord crashed = heardCrash.sessions.get(0);
      check("tracker: with the crash reason", crashed.endReason(), "Minecraft closed or crashed");
      check("tracker: with its id", crashed.sessionId(), sessionId);
      check("tracker: ending at the last save", crashed.endedAt(), (Long)lastSave);
      check("tracker: with its figures at the last save", plain(crashed.money()) + " " + crashed.durationSec(), "700 20");
      check("tracker: the session event's json", Json.string(crashed.toEventJson(), "endReason") + " " + Json.number(crashed.toEventJson(), "endedAt", 0L), "Minecraft closed or crashed " + lastSave);
      check("tracker: the lifetime keeps what the session earned", plain(afterCrash.totals().money()) + " " + afterCrash.totals().sessions(), "700 1");
      ProfitTracker third = ProfitTracker.open(crashFile, clock + 7_200_000L);
      Heard heardThird = new Heard();
      third.setListener(heardThird);
      check("tracker: the closed session is not reported again", heardThird.sessions.size(), 0);
      check("tracker: a new session after a crash gets a new id", !third.startSession(clock + 7_200_000L).equals(sessionId) && third.totals().sessions() == 2L, true);

      // A damaged file.
      Path damaged = dir("tracker-damaged").resolve("profit.json");
      Files.writeString(damaged, "{\"format\":1,\"trackerId\":\"abc\",\"lifetime\":{\"money\":\"12");
      ProfitTracker recovered = ProfitTracker.open(damaged, T0);
      check("tracker: a damaged file gives a fresh tracker", plain(recovered.totals().money()) + " " + recovered.totals().sessions(), "0 0");
      check("tracker: with a tracker id", CloudConfig.isUuid(recovered.trackerId()), true);
      try (Stream<Path> files = Files.list(damaged.getParent())) {
         check("tracker: the damaged file is kept aside", files.filter(p -> p.getFileName().toString().startsWith("profit.json.damaged-")).count(), 1L);
      }
      check("tracker: and a good file is written", Json.string(Json.object(Files.readString(damaged)), "trackerId"), recovered.trackerId());
      Path newer = dir("tracker-newer").resolve("profit.json");
      Files.writeString(newer, "{\"format\":99,\"trackerId\":\"" + recovered.trackerId() + "\",\"lifetime\":{}}");
      check("tracker: a file of an unknown version is set aside too", ProfitTracker.open(newer, T0).trackerId().equals(recovered.trackerId()), false);
      Path negative = dir("tracker-negative").resolve("profit.json");
      Files.writeString(negative, "{\"format\":1,\"trackerId\":\"" + recovered.trackerId() + "\",\"lifetime\":{\"money\":\"-5\"}}");
      check("tracker: a file with a negative total is set aside too", plain(ProfitTracker.open(negative, T0).totals().money()), "0");

      // Session figures and their reset.
      heard = new Heard();
      t = fresh("session", heard);
      check("tracker: no session at first", t.session(clock), null);
      read(t, "1000", "10");
      read(t, "1500", "15");
      String sid = t.startSession(clock);
      check("tracker: starting twice keeps the one session", t.startSession(clock + 5L), sid);
      check("tracker: a session start is reported with a sample", heard.sessions.size() + " " + heard.samples.size(), "1 1");
      check("tracker: the first record is open", heard.sessions.get(0).endedAt() == null && heard.sessions.get(0).endReason() == null, true);
      read(t, "2500", "40");
      t.caught(clock, 3);
      t.caught(clock, 1);
      int samplesBefore = heard.samples.size();
      t.sold(clock, 4);
      check("tracker: a sale sends a sample at once", heard.samples.size(), samplesBefore + 1);
      check("tracker: the sample carries the lifetime counters", plain(heard.samples.get(heard.samples.size() - 1).money()) + " " + heard.samples.get(heard.samples.size() - 1).fish() + " " + heard.samples.get(heard.samples.size() - 1).sold(), "1500 4 4");
      JsonObject sampleJson = heard.samples.get(heard.samples.size() - 1).toJson();
      check("tracker: the sample's json", Json.string(sampleJson, "trackerId").equals(t.trackerId()) + " " + Json.string(sampleJson, "money") + " " + Json.string(sampleJson, "sessionId").equals(sid), "true 1500 true");
      check("tracker: the session counts only its own time", plain(t.session(clock).money()) + " " + plain(t.session(clock).tokens()) + " " + t.session(clock).fish() + " " + t.session(clock).sold(), "1000 25 4 4");
      check("tracker: the lifetime counts all of it", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "1500 30");
      check("tracker: the last catch time", t.lastCatchAt(), clock);
      clock += 1000L;
      t.islandChanged(clock);
      check("tracker: reset of the session figures works", t.resetSession(clock), true);
      ProfitTracker.SessionRecord zeroed = t.session(clock);
      check("tracker: the session figures are zero", plain(zeroed.money()) + " " + plain(zeroed.tokens()) + " " + zeroed.fish() + " " + zeroed.sold() + " " + zeroed.islandSwitches() + " " + zeroed.durationSec(), "0 0 0 0 0 0");
      check("tracker: the session keeps its id", zeroed.sessionId(), sid);
      check("tracker: the lifetime totals stay", plain(t.totals().money()) + " " + t.totals().fish() + " " + t.totals().sold() + " " + t.totals().sessions(), "1500 4 4 1");
      read(t, "2600", "40");
      check("tracker: after the reset the session counts on", plain(t.session(clock).money()) + " " + plain(t.totals().money()), "100 1600");
      int sessionsBefore = heard.sessions.size();
      check("tracker: ending the session", t.endSession(clock, "Stopped from the dashboard"), true);
      ProfitTracker.SessionRecord ended = heard.sessions.get(heard.sessions.size() - 1);
      check("tracker: the end is reported", heard.sessions.size() + " " + ended.endReason() + " " + ended.endedAt(), sessionsBefore + 1 + " Stopped from the dashboard " + clock);
      check("tracker: no session afterwards", t.sessionOpen() + " " + t.endSession(clock, "again") + " " + t.resetSession(clock), "false false false");
      read(t, "2700", "40");
      check("tracker: earnings without a session reach the lifetime only", plain(t.totals().money()) + " " + plain(t.lastSession(clock).money()), "1700 100");
      check("tracker: the state snapshot parts", Json.string(t.totals().toJson(), "money") + " " + Json.number(t.totals().toJson(), "sessions", -1L) + " " + Json.string(ended.toStateJson(), "id").equals(sid), "1700 1 true");

      // Active and idle time.
      heard = new Heard();
      t = fresh("time", heard);
      t.startSession(clock);
      for (int i = 0; i < 100; i++) {
         clock += 1000L;
         t.tick(clock, true);
      }
      for (int i = 0; i < 40; i++) {
         clock += 1000L;
         t.tick(clock, false);
      }
      t.setPaused(clock, true);
      for (int i = 0; i < 20; i++) {
         clock += 1000L;
         t.tick(clock, true);
      }
      check("tracker: paused shows", t.paused(), true);
      t.setPaused(clock, false);
      clock += 30_000L;
      t.tick(clock, true);
      for (int i = 0; i < 10; i++) {
         clock += 1000L;
         t.tick(clock, true);
      }
      ProfitTracker.SessionRecord timed = t.session(clock);
      check("tracker: active time is the time spent working", timed.activeSec(), 110L);
      check("tracker: idle time is waiting, pauses and gaps", timed.idleSec(), 90L);
      check("tracker: together they are the duration", timed.durationSec(), 200L);
      check("tracker: lifetime fishing time is the active time", t.totals().fishingSec(), 110L);
      check("tracker: a session record every minute while open", heard.sessions.size(), 1 + 3);
      check("tracker: a sample every minute while open", heard.samples.size(), 1 + 3);
      t.endSession(clock, "Stopped in game");
      int quietSamples = heard.samples.size();
      for (int i = 0; i < 300; i++) {
         clock += 1000L;
         t.tick(clock, false);
      }
      check("tracker: no samples when nothing is open and nothing changed", heard.samples.size(), quietSamples);
      t.caught(clock, 1);
      for (int i = 0; i < 61; i++) {
         clock += 1000L;
         t.tick(clock, false);
      }
      check("tracker: a changed counter is sampled within a minute", heard.samples.size(), quietSamples + 1);
      check("tracker: time outside a session is not fishing time", t.totals().fishingSec(), 110L);

      // Rates.
      heard = new Heard();
      t = fresh("rates", heard);
      read(t, "0", "0");
      t.startSession(clock);
      long sessionStart = clock;
      while (clock < sessionStart + 1_800_000L) {
         clock += 1000L;
         t.tick(clock, true);
      }
      read(t, "3600", "90");
      while (clock < sessionStart + 3_600_000L) {
         clock += 1000L;
         t.tick(clock, true);
      }
      ProfitTracker.Rates rates = t.rates(clock);
      check("tracker: session rate per hour", plain(rates.moneyPerHour()) + " " + plain(rates.tokensPerHour()), "3600 90");
      check("tracker: session rate per minute", plain(rates.moneyPerMinute()) + " " + plain(rates.tokensPerMinute()), "60 1.5");
      check("tracker: rolling rate over the last hour", plain(rates.rollingMoneyPerHour()) + " " + plain(rates.rollingTokensPerHour()), "3600 90");
      while (clock < sessionStart + 2 * 3_600_000L + 120_000L) {
         clock += 1000L;
         t.tick(clock, true);
      }
      rates = t.rates(clock);
      check("tracker: the rolling rate forgets what is older than an hour", plain(rates.rollingMoneyPerHour()), "0");
      check("tracker: the session rate does not", plain(rates.moneyPerHour()).startsWith("17"), true);
      t.endSession(clock, "x");
      check("tracker: no session rate without a session", plain(t.rates(clock).moneyPerHour()), "0");

      // Earnings from chat.
      heard = new Heard();
      t = fresh("chat", heard);
      read(t, "100", "10");
      t.chatGain(clock, new BigDecimal("999"), new BigDecimal("9"));
      check("tracker: chat gains are ignored while the scoreboard is the source", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "0 0");
      t.setEarningsSource("chat");
      check("tracker: the source can be switched", t.earningsSource(), "chat");
      read(t, "600", "60");
      check("tracker: with chat as the source the scoreboard adds nothing", plain(t.totals().money()), "0");
      t.chatGain(clock, new BigDecimal("500"), null);
      t.chatGain(clock, null, new BigDecimal("50"));
      t.chatGain(clock, new BigDecimal("-5"), BigDecimal.ZERO);
      check("tracker: chat gains count", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "500 50");
      read(t, "100", "5");
      check("tracker: no ambiguous report from the scoreboard in chat mode", heard.activities.size(), 0);
      t.setEarningsSource("scoreboard");
      read(t, "150", "5");
      check("tracker: switching back counts nothing twice", plain(t.totals().money()) + " " + plain(t.totals().tokens()), "550 50");

      // Saving.
      List<Runnable> writes = new ArrayList<>();
      Executor counting = job -> {
         writes.add(job);
         job.run();
      };
      clock = T0;
      Path savedFile = dir("tracker").resolve("saving.json");
      t = ProfitTracker.open(savedFile, clock, counting);
      check("tracker: a new tracker writes its file at once", Files.exists(savedFile), true);
      t.startSession(clock);
      check("tracker: a session start is saved at once", writes.size(), 1);
      for (int i = 0; i < 35; i++) {
         clock += 1000L;
         t.tick(clock, true);
      }
      check("tracker: while things change, a save every 10 s at most", writes.size(), 1 + 3);
      t.endSession(clock, "Stopped in game");
      check("tracker: a session end is saved at once", writes.size(), 5);
      for (int i = 0; i < 35; i++) {
         clock += 1000L;
         t.tick(clock, false);
      }
      check("tracker: nothing changed, nothing written", writes.size(), 5);
      JsonObject saved = Json.object(Files.readString(savedFile));
      check("tracker: the file has a format version and the tracker id", Json.number(saved, "format", 0L) + " " + Json.string(saved, "trackerId").equals(t.trackerId()), "1 true");
      check("tracker: the file's session is closed", saved.get("session").isJsonNull() + " " + Json.string(Json.child(saved, "lastSession"), "endReason"), "true Stopped in game");
      try (Stream<Path> files = Files.list(savedFile.getParent())) {
         check("tracker: no temporary file is left behind", files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")), true);
      }
   }

   // ---------------------------------------------------------------- Event buffer

   static JsonObject data(String key, String value) {
      JsonObject json = new JsonObject();
      json.addProperty(key, value);
      return json;
   }

   static List<Long> seqs(List<EventBuffer.Event> events) {
      return events.stream().map(EventBuffer.Event::seq).toList();
   }

   static void eventBuffer() throws Exception {
      Path file = dir("buffer").resolve("events.jsonl");
      EventBuffer buffer = EventBuffer.open(file);
      String install = buffer.installId();
      check("buffer: a new buffer has an install id", CloudConfig.isUuid(install), true);
      check("buffer: seq starts at 1", buffer.add("chat", 1000L, data("text", "hello \"world\" é")), 1L);
      check("buffer: seq goes up by one", buffer.add("sample", 1001L, data("money", "5")) + " " + buffer.add("activity", 1002L, data("kind", "sold")), "2 3");
      check("buffer: nothing is handed out before it is on disk", buffer.peek(100, 1 << 20).size(), 0);
      buffer.flush();
      List<EventBuffer.Event> events = buffer.peek(100, 1 << 20);
      check("buffer: events come oldest first", seqs(events), List.of(1L, 2L, 3L));
      check("buffer: the id is installId:seq", events.get(0).id(), install + ":1");
      JsonObject wire = Json.object(events.get(0).json());
      check("buffer: the wire form of an event", Json.string(wire, "id") + " " + Json.number(wire, "seq", 0L) + " " + Json.number(wire, "ts", 0L) + " " + Json.string(wire, "type") + " " + Json.string(Json.child(wire, "data"), "text"),
         install + ":1 1 1000 chat hello \"world\" é");
      check("buffer: a frame takes at most what is asked", seqs(buffer.peek(2, 1 << 20)), List.of(1L, 2L));
      check("buffer: a frame stays under its byte limit but is never empty", seqs(buffer.peek(100, 10)), List.of(1L));

      EventBuffer reopened = EventBuffer.open(file);
      check("buffer: events survive a restart", seqs(reopened.peek(100, 1 << 20)), List.of(1L, 2L, 3L));
      check("buffer: the install id survives", reopened.installId(), install);
      check("buffer: the event text survives", reopened.peek(1, 1 << 20).get(0).json(), events.get(0).json());
      check("buffer: ack removes up to the seq", reopened.ack(2L) + " " + seqs(reopened.peek(100, 1 << 20)), "2 [3]");
      reopened.flush();
      reopened = EventBuffer.open(file);
      check("buffer: an ack survives a restart", seqs(reopened.peek(100, 1 << 20)), List.of(3L));
      reopened.ack(3L);
      reopened.flush();
      reopened = EventBuffer.open(file);
      check("buffer: empty after everything is acknowledged", reopened.size(), 0);
      check("buffer: the numbering carries on after a restart, also when empty", reopened.add("chat", 1L, data("text", "x")), 4L);
      reopened.flush();
      check("buffer: an ack for something never stored removes nothing", reopened.ack(0L), 0);

      // A torn last line, as a crash in the middle of a write leaves it.
      Files.writeString(file, "{\"k\":\"e\",\"seq\":5,\"ts\":7,\"type\":\"chat\",\"data\":{\"text\":\"hal", StandardOpenOption.APPEND);
      EventBuffer torn = EventBuffer.open(file);
      check("buffer: a torn last line is ignored", seqs(torn.peek(100, 1 << 20)), List.of(4L));
      check("buffer: the stream goes on under the same id", torn.installId(), install);
      long afterTorn = torn.add("chat", 1L, data("text", "after"));
      check("buffer: the torn line's number is not used again", afterTorn > 5L, true);
      torn.flush();
      EventBuffer afterTornAgain = EventBuffer.open(file);
      check("buffer: the file is clean again after the torn line", seqs(afterTornAgain.peek(100, 1 << 20)), List.of(4L, afterTorn));

      // A file that cannot be read at all.
      Path broken = dir("buffer-broken").resolve("events.jsonl");
      Files.write(broken, new byte[] {0, 0, 0, 0, 0, 0, 0, 0});
      EventBuffer fresh = EventBuffer.open(broken);
      check("buffer: an unreadable file gives an empty buffer", fresh.size() + " " + fresh.nextSeq(), "0 1");
      try (Stream<Path> files = Files.list(broken.getParent())) {
         check("buffer: the unreadable file is kept aside", files.filter(p -> p.getFileName().toString().startsWith("events.jsonl.damaged-")).count(), 1L);
      }
      check("buffer: and the stream gets a new id, so no event id repeats", CloudConfig.isUuid(fresh.installId()) && !fresh.installId().equals(install), true);

      // Bounds and the order of dropping.
      Path smallFile = dir("buffer-small").resolve("events.jsonl");
      EventBuffer small = EventBuffer.open(smallFile, 6, 1 << 20);
      small.add("sample", 1L, data("n", "s1"));
      small.add("chat", 1L, data("n", "c2"));
      small.add("activity", 1L, data("n", "a3"));
      small.add("chat", 1L, data("n", "c4"));
      small.add("session", 1L, data("n", "x5"));
      small.add("activity", 1L, data("n", "a6"));
      small.add("sample", 1L, data("n", "s7"));
      small.flush();
      check("buffer: when full the oldest chat goes first", seqs(small.peek(100, 1 << 20)), List.of(1L, 3L, 4L, 5L, 6L, 7L));
      small.add("sample", 1L, data("n", "s8"));
      small.add("sample", 1L, data("n", "s9"));
      small.flush();
      check("buffer: then the remaining chat, then the oldest activity", seqs(small.peek(100, 1 << 20)), List.of(1L, 5L, 6L, 7L, 8L, 9L));
      small.add("session", 1L, data("n", "x10"));
      small.add("session", 1L, data("n", "x11"));
      small.flush();
      check("buffer: samples and sessions go last, oldest first", seqs(small.peek(100, 1 << 20)), List.of(5L, 7L, 8L, 9L, 10L, 11L));
      long refused = small.add("chat", 1L, data("n", "c12"));
      small.flush();
      check("buffer: a chat line does not push out a sample", refused + " " + seqs(small.peek(100, 1 << 20)), "12 [5, 7, 8, 9, 10, 11]");
      check("buffer: drops are counted", small.dropped(), 6L);
      check("buffer: never more than the bound", small.size(), 6);
      EventBuffer smallAgain = EventBuffer.open(smallFile, 6, 1 << 20);
      check("buffer: drops survive a restart", seqs(smallAgain.peek(100, 1 << 20)) + " " + smallAgain.nextSeq(), "[5, 7, 8, 9, 10, 11] 13");

      EventBuffer bytes = EventBuffer.open(dir("buffer-bytes").resolve("events.jsonl"), 1000, 2000L);
      for (int i = 0; i < 50; i++) {
         bytes.add(i % 2 == 0 ? "chat" : "sample", 1L, data("text", "x".repeat(100)));
      }
      check("buffer: the byte bound holds", bytes.bytes() <= 2000L && bytes.size() > 0, true);
      bytes.flush();
      check("buffer: under the byte bound chat went first", bytes.peek(100, 1 << 20).stream().allMatch(e -> e.type().equals("sample")), true);
      check("buffer: an event that is too large is refused", bytes.add("chat", 1L, data("text", "x".repeat(EventBuffer.MAX_EVENT_BYTES))), 0L);
      check("buffer: an event without a type is refused", bytes.add("", 1L, data("a", "b")), 0L);
      JsonObject nan = new JsonObject();
      nan.addProperty("n", Double.NaN);
      check("buffer: an event that is not valid JSON is refused", bytes.add("chat", 1L, nan), 0L);
      check("buffer: the protocol's bounds", EventBuffer.MAX_EVENTS + " " + EventBuffer.MAX_BYTES + " " + EventBuffer.MAX_FRAME_EVENTS, "5000 4194304 100");

      // Clear, single drops, many threads.
      EventBuffer many = EventBuffer.open(dir("buffer-threads").resolve("events.jsonl"));
      Set<Long> given = Collections.synchronizedSet(new HashSet<>());
      List<Thread> threads = new ArrayList<>();
      for (int n = 0; n < 8; n++) {
         Thread thread = new Thread(() -> {
            for (int i = 0; i < 250; i++) {
               given.add(many.add("activity", 1L, data("a", "b")));
               if (i % 50 == 0) {
                  many.flush();
               }
            }
         });
         threads.add(thread);
         thread.start();
      }
      for (Thread thread : threads) {
         thread.join();
      }
      many.flush();
      check("buffer: many threads get distinct numbers", given.size() + " " + many.size(), "2000 2000");
      check("buffer: and the order holds", seqs(many.peek(5, 1 << 20)), List.of(1L, 2L, 3L, 4L, 5L));
      check("buffer: one event can be dropped", many.drop(3L) + " " + seqs(many.peek(4, 1 << 20)), "true [1, 2, 4, 5]");
      many.clear();
      many.flush();
      EventBuffer cleared = EventBuffer.open(dir("buffer-threads").resolve("events.jsonl"));
      check("buffer: clear empties it but keeps the numbering", cleared.size() + " " + cleared.nextSeq(), "0 2001");
      Path lines = dir("buffer-compact").resolve("events.jsonl");
      EventBuffer compact = EventBuffer.open(lines);
      for (int round = 0; round < 40; round++) {
         long last = 0L;
         for (int i = 0; i < 50; i++) {
            last = compact.add("chat", 1L, data("a", "b"));
         }
         compact.flush();
         compact.ack(last);
         compact.flush();
      }
      check("buffer: the file does not grow without end", Files.size(lines) < 60_000L, true);
   }

   // ---------------------------------------------------------------- Config and helpers

   static void configAndHelpers() throws Exception {
      check("url: https is taken", CloudConfig.normalizeUrl("https://Autofish.Example.org/"), "https://autofish.example.org");
      check("url: no scheme means https", CloudConfig.normalizeUrl("autofish.example.org"), "https://autofish.example.org");
      check("url: port and path are kept", CloudConfig.normalizeUrl("https://example.org:8443/fish/"), "https://example.org:8443/fish");
      check("url: http for localhost", CloudConfig.normalizeUrl("http://localhost:8787"), "http://localhost:8787");
      check("url: http for 127.0.0.1", CloudConfig.urlProblem("http://127.0.0.1:8787"), null);
      check("url: http for ::1", CloudConfig.normalizeUrl("http://[::1]:8787/"), "http://[::1]:8787");
      yes("url: http elsewhere is refused", CloudConfig.urlProblem("http://example.org") != null);
      yes("url: http for another loopback-looking name is refused", CloudConfig.urlProblem("http://localhost.example.org") != null);
      yes("url: http for a LAN address is refused", CloudConfig.urlProblem("http://192.168.1.5:8787") != null);
      yes("url: other schemes are refused", CloudConfig.urlProblem("ftp://example.org") != null && CloudConfig.urlProblem("ws://localhost") != null);
      yes("url: a user name is refused", CloudConfig.urlProblem("https://user:pw@example.org") != null);
      yes("url: a query is refused", CloudConfig.urlProblem("https://example.org/?a=b") != null);
      yes("url: empty is refused", CloudConfig.urlProblem("  ") != null && CloudConfig.urlProblem(null) != null);
      yes("url: nonsense is refused", CloudConfig.urlProblem("https://exa mple.org") != null);
      check("url: the websocket address", CloudConfig.webSocketUri("https://example.org:8443/fish").toString(), "wss://example.org:8443/fish/ws/device");
      check("url: the websocket address for development", CloudConfig.webSocketUri("http://localhost:8787").toString(), "ws://localhost:8787/ws/device");
      check("url: an api address", CloudConfig.httpUri("https://example.org", "/api/device/pair").toString(), "https://example.org/api/device/pair");

      Path file = dir("config").resolve(CloudConfig.FILE_NAME);
      CloudConfig config = CloudConfig.load(file);
      check("config: a fresh config is off and not paired", config.enabled() + " " + config.paired() + " [" + config.backendUrl() + "] " + config.commandSeq(), "false false [] 0");
      check("config: default settings", config.settings(), CloudSettings.DEFAULTS);
      config.setEnabled(true);
      config.setBackendUrl("https://example.org");
      config.setPairing("dev-1", TOKEN, "Gaming  PC\n");
      config.setCommandSeq(41L);
      JsonObject settings = Json.object("{\"tokenRate\":\"1000\",\"autoScreenshots\":false,\"screenshotIntervalSec\":5,\"forwardChat\":false,\"earningsSource\":\"chat\",\"moneyLabel\":\"Money Made\",\"tokenLabel\":\"\",\"future\":1}");
      check("config: settings are taken over", config.mergeSettings(settings), true);
      check("config: the same settings again change nothing", config.mergeSettings(settings), false);
      check("config: saving works", config.save(), true);
      String text = Files.readString(file);
      yes("config: the token is in the file", text.contains(TOKEN));
      if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
         check("config: the file is for its owner alone", Files.getPosixFilePermissions(file), EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      }
      try (Stream<Path> files = Files.list(file.getParent())) {
         check("config: no temporary file is left behind", files.map(p -> p.getFileName().toString()).toList(), List.of(CloudConfig.FILE_NAME));
      }
      CloudConfig loaded = CloudConfig.load(file);
      check("config: everything comes back", loaded.enabled() + " " + loaded.backendUrl() + " " + loaded.paired() + " " + loaded.deviceId() + " " + loaded.deviceName() + " " + loaded.commandSeq() + " " + loaded.installId().equals(config.installId()),
         "true https://example.org true dev-1 Gaming PC 41 true");
      check("config: the token comes back", loaded.token(), TOKEN);
      CloudSettings s = loaded.settings();
      check("config: the cached settings come back", plain(s.tokenRate()) + " " + s.autoScreenshots() + " " + s.screenshotIntervalSec() + " " + s.forwardChat() + " " + s.earningsSource() + " [" + s.moneyLabel() + "] [" + s.tokenLabel() + "]",
         "1000 false 60 false chat [Money Made] []");
      check("config: a partial settings frame keeps the rest", loaded.mergeSettings(Json.object("{\"tokenRate\":\"2500\"}")) + " " + plain(loaded.settings().tokenRate()) + " " + loaded.settings().earningsSource(), "true 2500 chat");
      check("settings: the combined value", plain(loaded.settings().combined(bd("1000"), bd("2"))), "6000");
      yes("config: toString hides the token", !config.toString().contains(TOKEN) && config.toString().contains("token=set"));
      loaded.forgetToken(true);
      loaded.save();
      CloudConfig forgotten = CloudConfig.load(file);
      check("config: a forgotten token is gone from the file", forgotten.paired() + " " + forgotten.revoked() + " " + Files.readString(file).contains(TOKEN) + " " + forgotten.commandSeq(), "false true false 0");

      Path bad = dir("config-bad").resolve(CloudConfig.FILE_NAME);
      Files.writeString(bad, "{\"enabled\":true,\"token\":\"" + TOKEN);
      CloudConfig recovered = CloudConfig.load(bad);
      check("config: a damaged file gives a fresh config", recovered.enabled() + " " + recovered.paired(), "false false");
      try (Stream<Path> files = Files.list(bad.getParent())) {
         check("config: the damaged file is kept aside", files.filter(p -> p.getFileName().toString().contains(".damaged-")).count(), 1L);
      }

      check("settings: defaults for nothing", CloudSettings.from(null), CloudSettings.DEFAULTS);
      check("settings: wrong kinds keep the defaults", CloudSettings.from(Json.object("{\"tokenRate\":true,\"autoScreenshots\":\"yes\",\"screenshotIntervalSec\":\"x\",\"earningsSource\":\"moon\"}")), CloudSettings.DEFAULTS);
      check("settings: the interval is kept within its bounds", CloudSettings.from(Json.object("{\"screenshotIntervalSec\":999999999}")).screenshotIntervalSec(), 86_400);
      check("settings: a numeric token rate is understood too", plain(CloudSettings.from(Json.object("{\"tokenRate\":1500}")).tokenRate()), "1500");

      RateLimiter limiter = RateLimiter.forChat();
      check("rate limit: a burst of three", limiter.tryAcquire(0L) + " " + limiter.tryAcquire(1L) + " " + limiter.tryAcquire(2L) + " " + limiter.tryAcquire(3L), "true true true false");
      check("rate limit: one more after a second", limiter.tryAcquire(1010L) + " " + limiter.tryAcquire(1020L), "true false");
      check("rate limit: the burst comes back after a quiet spell", limiter.tryAcquire(60_000L) + " " + limiter.tryAcquire(60_001L) + " " + limiter.tryAcquire(60_002L) + " " + limiter.tryAcquire(60_003L), "true true true false");
      check("rate limit: a clock running backwards gains nothing", limiter.tryAcquire(50_000L), false);

      check("command text: fine", RemoteCommand.textProblem("chat", "hello there"), null);
      check("command text: a command without slash", RemoteCommand.textProblem("command", "fishing"), null);
      yes("command text: empty", RemoteCommand.textProblem("chat", " ") != null && RemoteCommand.textProblem("chat", null) != null);
      yes("command text: too long", RemoteCommand.textProblem("chat", "x".repeat(257)) != null && RemoteCommand.textProblem("chat", "x".repeat(256)) == null);
      yes("command text: line break", RemoteCommand.textProblem("chat", "a\nb") != null);
      yes("command text: control character", RemoteCommand.textProblem("command", "a\u0007b") != null);
      check("command text: a formatting code", RemoteCommand.textProblem("chat", "\u00a7cred"), "Formatting codes (\u00a7) cannot be sent.");
      check("command text: a formatting code in a command", RemoteCommand.textProblem("command", "msg bob \u00a7lhi"), "Formatting codes (\u00a7) cannot be sent.");
      yes("command text: chat starting with a slash", RemoteCommand.textProblem("chat", "/op me") != null);
      yes("command text: command with a leading slash", RemoteCommand.textProblem("command", "/fishing") != null);
      check("command types", RemoteCommand.TYPES.size(), 12);

      check("pairing code: lower case with a space", CloudLink.normalizeCode("k7qm 2xpd"), "K7QM-2XPD");
      check("pairing code: with the dash", CloudLink.normalizeCode("K7QM-2XPD"), "K7QM-2XPD");
      check("pairing code: too short", CloudLink.normalizeCode("K7QM-2XP"), null);
      check("pairing code: a letter outside the alphabet", CloudLink.normalizeCode("K7QM-2XP0"), null);

      long[] plainWaits = {1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L};
      boolean backoffOk = true;
      for (int attempt = 0; attempt < plainWaits.length; attempt++) {
         backoffOk &= CloudLink.backoffMillis(attempt, 0.5) == plainWaits[attempt];
         backoffOk &= CloudLink.backoffMillis(attempt, 0.0) == Math.round(plainWaits[attempt] * 0.75);
         backoffOk &= CloudLink.backoffMillis(attempt, 1.0) == Math.round(plainWaits[attempt] * 1.25);
      }
      yes("backoff: 1 s doubling to 60 s, 25 % jitter either way", backoffOk);
      check("backoff: stays capped for ever", CloudLink.backoffMillis(1000, 0.5), 60000L);
      check("protocol timings", CloudLink.STABLE_MS + " " + CloudLink.PING_IDLE_MS + " " + CloudLink.RECEIVE_TIMEOUT_MS + " " + CloudLink.STATE_MIN_MS + " " + CloudLink.STATE_MAX_MS, "30000 10000 30000 60000 60000");
      CloudLink.Timing defaults = new CloudLink.Timing();
      check("the link uses the protocol timings by default", defaults.backoffBaseMs + " " + defaults.backoffCapMs + " " + defaults.stableMs + " " + defaults.pingIdleMs + " " + defaults.receiveTimeoutMs + " " + defaults.stateMinMs + " " + defaults.stateMaxMs,
         "1000 60000 30000 10000 30000 60000 60000");

      // Pictures.
      int w = 2560;
      int h = 1440;
      int[] pixels = gradient(w, h);
      ScreenshotEncoder.Picture jpeg = ScreenshotEncoder.encode(pixels, w, h);
      check("picture: scaled to 1280 wide, as JPEG", jpeg.contentType() + " " + jpeg.width() + "x" + jpeg.height(), "image/jpeg 1280x720");
      java.awt.image.BufferedImage decoded = javax.imageio.ImageIO.read(new ByteArrayInputStream(jpeg.bytes()));
      check("picture: the JPEG can be read back", decoded.getWidth() + "x" + decoded.getHeight(), "1280x720");
      int corner = decoded.getRGB(1270, 10);
      yes("picture: and shows the same colours", Math.abs((corner >> 16 & 0xFF) - 253) < 16 && Math.abs((corner >> 8 & 0xFF) - 3) < 16);
      yes("picture: within the upload limit", jpeg.bytes().length <= ScreenshotEncoder.MAX_BYTES);
      ScreenshotEncoder.Picture smallPicture = ScreenshotEncoder.encode(gradient(320, 200), 320, 200);
      check("picture: a small picture is not scaled up", smallPicture.width() + "x" + smallPicture.height(), "320x200");
      ScreenshotEncoder.jpegAllowed = false;
      try {
         ScreenshotEncoder.Picture png = ScreenshotEncoder.encode(pixels, w, h);
         check("picture: without JPEG support it falls back to PNG", png.contentType() + " " + png.width() + "x" + png.height(), "image/png 1280x720");
         java.awt.image.BufferedImage decodedPng = javax.imageio.ImageIO.read(new ByteArrayInputStream(png.bytes()));
         int[] scaled = ScreenshotEncoder.scale(pixels, w, h, 1280, 720);
         check("picture: the PNG holds the scaled pixels exactly", (decodedPng.getRGB(700, 300) & 0xFFFFFF) + " " + (decodedPng.getRGB(0, 719) & 0xFFFFFF), scaled[300 * 1280 + 700] + " " + scaled[719 * 1280]);
      } finally {
         ScreenshotEncoder.jpegAllowed = true;
      }
      int[] noise = new int[1280 * 720];
      java.util.Random random = new java.util.Random(7L);
      for (int i = 0; i < noise.length; i++) {
         noise[i] = random.nextInt(0x1000000);
      }
      ScreenshotEncoder.Picture squeezed = ScreenshotEncoder.encode(noise, 1280, 720, 1280, 0.8F, 200_000);
      yes("picture: made smaller until it fits the limit", squeezed.bytes().length <= 200_000 && squeezed.width() < 1280);
      boolean refused = false;
      try {
         ScreenshotEncoder.encode(new int[10], 100, 100);
      } catch (IllegalArgumentException e) {
         refused = true;
      }
      yes("picture: pixels that do not match the size are refused", refused);
   }

   static int[] gradient(int w, int h) {
      int[] pixels = new int[w * h];
      for (int y = 0; y < h; y++) {
         for (int x = 0; x < w; x++) {
            pixels[y * w + x] = (x * 255 / (w - 1)) << 16 | (y * 255 / (h - 1)) << 8 | 0x40;
         }
      }
      return pixels;
   }

   // ---------------------------------------------------------------- The stand-in backend

   /** One HTTP request the stand-in received. */
   record HttpSeen(String method, String path, Map<String, String> headers, byte[] body) {
      String text() {
         return new String(this.body, StandardCharsets.UTF_8);
      }
   }

   /** One device WebSocket at the stand-in. */
   static final class Conn {
      final Socket socket;
      final OutputStream out;
      final Map<String, String> headers;
      final List<JsonObject> frames = new CopyOnWriteArrayList<>();
      final List<Long> arrivals = new CopyOnWriteArrayList<>();
      volatile int closeCodeFromMod = -1;
      volatile boolean gone;

      Conn(Socket socket, OutputStream out, Map<String, String> headers) {
         this.socket = socket;
         this.out = out;
         this.headers = headers;
      }

      List<JsonObject> of(String type) {
         return this.frames.stream().filter(f -> type.equals(Json.string(f, "t"))).toList();
      }

      JsonObject find(Predicate<JsonObject> wanted) {
         return this.frames.stream().filter(wanted).findFirst().orElse(null);
      }

      /** Waits for a frame and returns it; null after the timeout. */
      JsonObject await(Predicate<JsonObject> wanted, long timeoutMs) {
         eventually(() -> this.find(wanted) != null, timeoutMs);
         return this.find(wanted);
      }

      JsonObject cmdStatus(String id, String status) {
         return this.await(f -> "cmd".equals(Json.string(f, "t")) && id.equals(Json.string(f, "id")) && status.equals(Json.string(f, "status")), 3000L);
      }

      void send(String text) {
         this.frame(1, text.getBytes(StandardCharsets.UTF_8));
      }

      void close(int code) {
         this.frame(8, new byte[] {(byte)(code >> 8), (byte)code});
      }

      /** Cuts the connection without a close frame, as a network failure does. */
      void kill() {
         this.gone = true;
         try {
            this.socket.close();
         } catch (IOException e) {
            // Already closed.
         }
      }

      synchronized void frame(int opcode, byte[] payload) {
         try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            bytes.write(0x80 | opcode);
            if (payload.length < 126) {
               bytes.write(payload.length);
            } else if (payload.length < 65536) {
               bytes.write(126);
               bytes.write(payload.length >> 8);
               bytes.write(payload.length);
            } else {
               bytes.write(127);
               for (int shift = 56; shift >= 0; shift -= 8) {
                  bytes.write((int)((long)payload.length >> shift));
               }
            }
            bytes.write(payload);
            this.out.write(bytes.toByteArray());
            this.out.flush();
         } catch (IOException e) {
            this.gone = true;
         }
      }
   }

   /** The stand-in backend: pairing, unpairing and screenshots over HTTP, and the device WebSocket. */
   static final class StandIn {
      private ServerSocket server;
      int port;
      final List<Conn> conns = new CopyOnWriteArrayList<>();
      final List<HttpSeen> requests = new CopyOnWriteArrayList<>();
      final AtomicInteger upgrades = new AtomicInteger();
      final AtomicInteger screenshotFailures = new AtomicInteger();
      volatile String token = TOKEN;
      volatile boolean refuseUpgrade;
      volatile boolean autoWelcome = true;
      volatile boolean autoAck = true;
      volatile boolean autoPong = true;
      /** The stand-in breaks the connection when a frame holds more events than this, or an event with this text. */
      volatile int breakOnEventsOver = Integer.MAX_VALUE;
      volatile String breakOnText;
      volatile long clockSkew;
      volatile int pairStatus = 200;
      volatile String settings = "{\"tokenRate\":\"1000\",\"autoScreenshots\":true,\"screenshotIntervalSec\":1200,\"forwardChat\":true,\"earningsSource\":\"scoreboard\",\"moneyLabel\":\"\",\"tokenLabel\":\"\"}";

      long now() {
         return System.currentTimeMillis() + this.clockSkew;
      }

      void start(int wantedPort) throws IOException {
         ServerSocket socket = new ServerSocket();
         socket.setReuseAddress(true);
         socket.bind(new InetSocketAddress("127.0.0.1", wantedPort));
         this.server = socket;
         this.port = socket.getLocalPort();
         Thread thread = new Thread(() -> {
            while (!socket.isClosed()) {
               try {
                  Socket client = socket.accept();
                  Thread handler = new Thread(() -> this.handle(client), "stand-in connection");
                  handler.setDaemon(true);
                  handler.start();
               } catch (IOException e) {
                  return;
               }
            }
         }, "stand-in backend");
         thread.setDaemon(true);
         thread.start();
      }

      /** The backend goes away: no more connections, and the open ones break. */
      void stop() {
         try {
            this.server.close();
         } catch (IOException e) {
            // Already closed.
         }
         for (Conn conn : this.conns) {
            conn.kill();
         }
      }

      Conn conn(int number, long timeoutMs) {
         eventually(() -> this.conns.size() >= number, timeoutMs);
         return this.conns.size() >= number ? this.conns.get(number - 1) : null;
      }

      List<HttpSeen> requests(String path) {
         return this.requests.stream().filter(r -> r.path().equals(path)).toList();
      }

      private void handle(Socket client) {
         try (client) {
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            while (matched < 4) {
               int b = in.read();
               if (b < 0) {
                  return;
               }
               head.write(b);
               matched = b == "\r\n\r\n".charAt(matched) ? matched + 1 : b == '\r' ? 1 : 0;
            }
            String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n");
            String[] request = lines[0].split(" ");
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
               int colon = lines[i].indexOf(':');
               if (colon > 0) {
                  headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
               }
            }
            if ("websocket".equalsIgnoreCase(headers.get("upgrade")) && request[1].equals("/ws/device")) {
               this.upgrades.incrementAndGet();
               if (this.refuseUpgrade || !("Bearer " + this.token).equals(headers.get("authorization"))) {
                  out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                  out.flush();
                  return;
               }
               String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                  .digest((headers.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
               out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
               out.flush();
               Conn conn = new Conn(client, out, headers);
               this.conns.add(conn);
               this.webSocket(conn, in);
               conn.gone = true;
               return;
            }
            int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            byte[] body = in.readNBytes(length);
            HttpSeen seen = new HttpSeen(request[0], request[1], headers, body);
            this.requests.add(seen);
            int status = 404;
            String answer = "{\"error\":\"Not found.\"}";
            boolean authorized = ("Bearer " + this.token).equals(headers.get("authorization"));
            switch (request[0] + " " + request[1]) {
               case "POST /api/device/pair" -> {
                  status = this.pairStatus;
                  answer = status == 200
                     ? "{\"deviceId\":\"7f1c6a1e-5d0b-4f6e-9a57-0d7e6f0f2b11\",\"token\":\"" + this.token + "\",\"name\":\"" + Json.string(Json.object(seen.text()), "name") + "\"}"
                     : status == 429 ? "{\"error\":\"Too many attempts. Try again later.\"}" : "{\"error\":\"That pairing code is not valid or has expired.\"}";
               }
               case "POST /api/device/unpair" -> {
                  status = authorized ? 200 : 401;
                  answer = authorized ? "{\"ok\":true}" : "{\"error\":\"Unauthorized.\"}";
               }
               case "POST /api/device/screenshots" -> {
                  if (!authorized) {
                     status = 401;
                     answer = "{\"error\":\"Unauthorized.\"}";
                  } else if (this.screenshotFailures.getAndDecrement() > 0) {
                     status = 500;
                     answer = "{\"error\":\"Try again.\"}";
                  } else {
                     status = 200;
                     answer = "{\"id\":\"" + headers.get("x-screenshot-id") + "\"}";
                  }
               }
               default -> {
               }
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            out.write(("HTTP/1.1 " + status + " X\r\nContent-Type: application/json\r\nContent-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(bytes);
            out.flush();
         } catch (Exception e) {
            // The connection broke; a test that needed it will notice.
         }
      }

      /** Reads the mod's frames (masked, as RFC 6455 wants from a client) until the connection ends. */
      private void webSocket(Conn conn, InputStream in) throws IOException {
         ByteArrayOutputStream message = new ByteArrayOutputStream();
         while (true) {
            int b0 = in.read();
            int b1 = in.read();
            if (b0 < 0 || b1 < 0) {
               return;
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long length = b1 & 0x7F;
            if (length == 126) {
               length = (long)in.read() << 8 | in.read();
            } else if (length == 127) {
               length = 0L;
               for (int i = 0; i < 8; i++) {
                  length = length << 8 | in.read();
               }
            }
            byte[] mask = masked ? in.readNBytes(4) : new byte[4];
            byte[] payload = in.readNBytes((int)length);
            if (payload.length != length) {
               return;
            }
            for (int i = 0; i < payload.length; i++) {
               payload[i] ^= mask[i % 4];
            }
            if (!masked) {
               conn.frames.add(Json.object("{\"t\":\"protocol-error\",\"why\":\"unmasked frame from the client\"}"));
            }
            switch (opcode) {
               case 0, 1 -> {
                  message.write(payload);
                  if (fin) {
                     String text = message.toString(StandardCharsets.UTF_8);
                     message.reset();
                     JsonObject json = Json.object(text);
                     if (json == null) {
                        json = Json.object("{\"t\":\"protocol-error\",\"why\":\"not a JSON object\"}");
                     }
                     conn.arrivals.add(System.nanoTime() / 1_000_000L);
                     conn.frames.add(json);
                     this.react(conn, json);
                  }
               }
               case 8 -> {
                  conn.closeCodeFromMod = payload.length >= 2 ? (payload[0] & 0xFF) << 8 | payload[1] & 0xFF : 1005;
                  conn.frame(8, payload.length >= 2 ? Arrays.copyOf(payload, 2) : new byte[0]);
                  return;
               }
               case 9 -> conn.frame(10, payload);
               default -> {
               }
            }
         }
      }

      private void react(Conn conn, JsonObject json) {
         String type = Json.string(json, "t");
         if ("hello".equals(type) && this.autoWelcome) {
            conn.send("{\"t\":\"welcome\",\"serverTime\":" + this.now() + ",\"deviceId\":\"7f1c6a1e-5d0b-4f6e-9a57-0d7e6f0f2b11\",\"deviceName\":\"Gaming PC\",\"settings\":" + this.settings + ",\"extra\":true}");
         } else if ("events".equals(type) && (json.getAsJsonArray("events").size() > this.breakOnEventsOver
            || this.breakOnText != null && json.toString().contains(this.breakOnText))) {
            conn.kill();
         } else if ("events".equals(type) && this.autoAck) {
            long highest = 0L;
            for (JsonElement event : json.getAsJsonArray("events")) {
               highest = Math.max(highest, Json.number(event.getAsJsonObject(), "seq", 0L));
            }
            conn.send("{\"t\":\"ack\",\"seq\":" + highest + "}");
         } else if ("ping".equals(type) && this.autoPong) {
            conn.send("{\"t\":\"pong\",\"ts\":" + Json.number(json, "ts", 0L) + ",\"now\":" + this.now() + "}");
         }
      }
   }

   static CloudLink.Timing fast() {
      CloudLink.Timing timing = new CloudLink.Timing();
      timing.tickMs = 10L;
      timing.backoffBaseMs = 60L;
      timing.backoffCapMs = 300L;
      timing.pingIdleMs = 400L;
      timing.receiveTimeoutMs = 1500L;
      timing.stateMinMs = 100L;
      timing.stateMaxMs = 500L;
      timing.flushEveryMs = 20L;
      timing.ackTimeoutMs = 4000L;
      timing.connectTimeoutMs = 3000L;
      timing.httpTimeoutMs = 3000L;
      timing.uploadTimeoutMs = 5000L;
      timing.uploadBackoffMs = new long[] {50L, 100L};
      return timing;
   }

   /** A config file as it is after pairing. */
   static CloudConfig pairedConfig(Path folder, int port) throws IOException {
      Path file = folder.resolve(CloudConfig.FILE_NAME);
      Files.writeString(file, "{\"enabled\":true,\"backendUrl\":\"http://127.0.0.1:" + port + "\",\"token\":\"" + TOKEN + "\",\"deviceId\":\"7f1c6a1e-5d0b-4f6e-9a57-0d7e6f0f2b11\",\"deviceName\":\"Gaming PC\"}");
      return CloudConfig.load(file);
   }

   static String cmd(String id, long seq, String type, String args, long expiresAt) {
      return "{\"t\":\"cmd\",\"id\":\"" + id + "\",\"seq\":" + seq + ",\"type\":\"" + type + "\",\"args\":" + args + ",\"issuedAt\":" + (expiresAt - 30_000L) + ",\"expiresAt\":" + expiresAt + "}";
   }

   static List<Long> eventSeqs(Conn conn) {
      List<Long> seqs = new ArrayList<>();
      for (JsonObject frame : conn.of("events")) {
         for (JsonElement event : frame.getAsJsonArray("events")) {
            seqs.add(Json.number(event.getAsJsonObject(), "seq", 0L));
         }
      }
      return seqs;
   }

   static <T> T get(CompletableFuture<T> future) throws Exception {
      return future.get(15L, TimeUnit.SECONDS);
   }

   // ---------------------------------------------------------------- The link: pairing to unpairing

   static void linkMainScenario() throws Exception {
      StandIn backend = new StandIn();
      backend.clockSkew = 3_600_000L;
      backend.start(0);
      Path folder = dir("link-main");
      CloudConfig config = CloudConfig.load(folder.resolve(CloudConfig.FILE_NAME));
      EventBuffer buffer = EventBuffer.open(folder.resolve(EventBuffer.FILE_NAME));
      String trackerId = "0b0e8a52-58a5-4c3c-9d0e-3c8f0c8f7a10";
      CloudLink link = new CloudLink(config, buffer, "1.15.0", trackerId, fast());
      check("link: before start it is off", link.status().state(), CloudLink.State.DISABLED);
      link.start();
      link.start();
      yes("link: a plain http address elsewhere is refused", link.setBackendUrl("http://example.org") != null);
      check("link: the stand-in's address is taken", link.setBackendUrl("http://127.0.0.1:" + backend.port + "/"), null);
      pause(100L);
      check("link: switched off until enabled", link.status().state(), CloudLink.State.DISABLED);
      link.setEnabled(true);
      yes("link: enabled without a token is 'not paired'", eventually(() -> link.status().state() == CloudLink.State.NOT_PAIRED, 2000L));
      check("link: no events are collected before pairing", link.event("chat", data("text", "early")), 0L);
      check("link: installId of config and buffer agree", config.installId(), buffer.installId());

      CloudLink.Result result = get(link.pair("not a code", "Gaming PC"));
      check("link: a malformed pairing code is refused here", result.ok() + " " + backend.requests.size(), "false 0");
      backend.pairStatus = 404;
      result = get(link.pair("AAAA-BBBB", "Gaming PC"));
      check("link: the backend's refusal is passed on in its words", result.ok() + " " + result.message(), "false That pairing code is not valid or has expired.");
      check("link: still not paired", config.paired(), false);
      backend.pairStatus = 200;
      result = get(link.pair("k7qm 2xpd", "Gaming PC"));
      check("link: pairing works", result.ok() + " " + result.message(), "true Paired as \"Gaming PC\".");
      HttpSeen pairRequest = backend.requests("/api/device/pair").get(1);
      JsonObject pairBody = Json.object(pairRequest.text());
      check("link: the pairing request", pairRequest.method() + " " + Json.string(pairBody, "code") + " " + Json.string(pairBody, "name") + " " + Json.string(pairBody, "modVersion") + " " + pairRequest.headers().containsKey("authorization"),
         "POST K7QM-2XPD Gaming PC 1.15.0 false");
      check("link: the token is stored", config.paired() + " " + TOKEN.equals(config.token()) + " " + config.deviceId(), "true true 7f1c6a1e-5d0b-4f6e-9a57-0d7e6f0f2b11");
      yes("link: and saved to the config file", eventually(() -> {
         try {
            return Files.readString(config.file()).contains(TOKEN);
         } catch (IOException e) {
            return false;
         }
      }, 2000L));
      result = get(link.pair("K7QM-2XPD", "Again"));
      check("link: pairing twice is refused", result.ok(), false);
      check("link: the address cannot be changed while paired, so the token goes nowhere else",
         link.setBackendUrl("https://elsewhere.example.org") + " " + config.backendUrl().equals("http://127.0.0.1:" + backend.port), "Unpair this device before changing the address. true");
      check("link: setting the same address again is fine", link.setBackendUrl("http://127.0.0.1:" + backend.port), null);

      Conn conn = backend.conn(1, 5000L);
      yes("link: after pairing the socket connects", conn != null);
      check("link: with the token as bearer", conn.headers.get("authorization"), "Bearer " + TOKEN);
      JsonObject hello = conn.await(f -> "hello".equals(Json.string(f, "t")), 3000L);
      check("link: hello is the first frame", conn.frames.get(0) == hello, true);
      check("link: hello's fields", Json.number(hello, "protocol", 0L) + " " + Json.string(hello, "modVersion") + " " + Json.string(hello, "installId").equals(buffer.installId()) + " " + Json.string(hello, "trackerId").equals(trackerId) + " "
         + Json.number(hello, "lastCommandSeq", -1L) + " " + Json.number(hello, "buffered", -1L), "1 1.15.0 true true 0 0");
      yes("link: connected after welcome", eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 3000L));
      yes("link: connected since a moment ago", Math.abs(System.currentTimeMillis() - link.status().since()) < 5000L);
      check("link: the status text", link.status().text(System.currentTimeMillis()), "Connected");
      CloudSettings first = link.pollSettingsChange();
      check("link: the settings from welcome are offered once", first != null && link.pollSettingsChange() == null, true);
      check("link: and hold the backend's values", plain(link.settings().tokenRate()) + " " + link.settings().screenshotIntervalSec(), "1000 1200");
      yes("link: the backend's clock is learned from welcome", Math.abs(link.serverTimeMillis() - backend.now()) < 2000L);

      // State.
      JsonObject state = new JsonObject();
      state.addProperty("inWorld", true);
      state.add("server", com.google.gson.JsonNull.INSTANCE);
      state.addProperty("n", 1);
      link.publishState(state);
      JsonObject stateFrame = conn.await(f -> "state".equals(Json.string(f, "t")), 3000L);
      yes("link: the state is sent", stateFrame != null);
      check("link: as a snapshot with a time", Json.bool(Json.child(stateFrame, "state"), "inWorld", false) + " " + Json.number(Json.child(stateFrame, "state"), "n", 0L) + " " + (Json.number(stateFrame, "ts", 0L) > 0L) + " " + Json.child(stateFrame, "state").get("server").isJsonNull(), "true 1 true true");
      int statesSoFar = conn.of("state").size();
      yes("link: an unchanged state is sent again after a while", eventually(() -> conn.of("state").size() >= statesSoFar + 2, 3000L));
      int before = conn.of("state").size();
      for (int i = 2; i <= 40; i++) {
         state.addProperty("n", i);
         link.publishState(state);
         pause(10L);
      }
      yes("link: the latest state arrives", conn.await(f -> "state".equals(Json.string(f, "t")) && Json.number(Json.child(f, "state"), "n", 0L) == 40L, 3000L) != null);
      int during = conn.of("state").size() - before;
      yes("link: many quick changes are not all sent (" + during + " frames for 39 changes)", during >= 2 && during <= 8);
      List<JsonObject> states = conn.of("state");
      long shortest = Long.MAX_VALUE;
      for (int i = 1; i < states.size(); i++) {
         shortest = Math.min(shortest, Json.number(states.get(i), "ts", 0L) - Json.number(states.get(i - 1), "ts", 0L));
      }
      yes("link: never two states closer than the minimum (" + shortest + " ms)", shortest >= 95L);

      // Events with acknowledgements.
      long s1 = link.event("activity", data("kind", "fishing_started"));
      long s2 = link.event("chat", data("text", "hi"));
      long s3 = link.event("sample", data("money", "5"));
      check("link: events get rising numbers", s1 + " " + s2 + " " + s3, "1 2 3");
      yes("link: the events arrive", eventually(() -> eventSeqs(conn).size() == 3, 3000L));
      check("link: oldest first", eventSeqs(conn), List.of(1L, 2L, 3L));
      JsonObject firstEvent = conn.of("events").get(0).getAsJsonArray("events").get(0).getAsJsonObject();
      check("link: an event on the wire", Json.string(firstEvent, "id") + " " + Json.string(firstEvent, "type") + " " + Json.string(Json.child(firstEvent, "data"), "kind") + " " + (Json.number(firstEvent, "ts", 0L) > 0L),
         buffer.installId() + ":1 activity fishing_started true");
      yes("link: acknowledged events leave the buffer", eventually(() -> buffer.size() == 0, 3000L));
      for (int i = 0; i < 250; i++) {
         link.event("chat", data("text", "line " + i));
      }
      yes("link: a long queue is delivered", eventually(() -> buffer.size() == 0 && eventSeqs(conn).size() == 253, 5000L));
      yes("link: in frames of at most 100 events", conn.of("events").stream().allMatch(f -> f.getAsJsonArray("events").size() <= 100));
      check("link: each event once and in order", eventSeqs(conn).equals(java.util.stream.LongStream.rangeClosed(1L, 253L).boxed().toList()), true);

      // Commands. The stand-in's clock is an hour ahead of this computer's.
      conn.send(cmd("c-1", 1L, "sell", "{}", backend.now() + 30_000L));
      yes("link: a command is answered with 'received'", conn.cmdStatus("c-1", "received") != null);
      RemoteCommand[] polled = new RemoteCommand[1];
      yes("link: and handed to the game thread", eventually(() -> (polled[0] = link.pollCommand()) != null, 2000L));
      check("link: the command as the game thread gets it", polled[0] == null ? null : polled[0].id() + " " + polled[0].seq() + " " + polled[0].type() + " " + polled[0].args() + " " + (polled[0].expiresAt() - polled[0].issuedAt()), "c-1 1 sell {} 30000");
      check("link: only once", link.pollCommand(), null);
      conn.send(cmd("c-1", 2L, "sell", "{}", backend.now() + 30_000L));
      JsonObject replay = conn.cmdStatus("c-1", "failed");
      yes("link: the same id again is refused", replay != null && Json.string(replay, "message").contains("received before"));
      conn.send(cmd("c-old", 1L, "start", "{}", backend.now() + 30_000L));
      yes("link: an old seq is refused", conn.cmdStatus("c-old", "failed") != null);
      conn.send(cmd("c-expired", 5L, "start", "{}", System.currentTimeMillis() + 600_000L));
      JsonObject expired = conn.cmdStatus("c-expired", "failed");
      yes("link: a command past its time by the backend's clock is refused", expired != null && Json.string(expired, "message").contains("expired"));
      conn.send("{\"t\":\"cmd\",\"id\":\"c-noexp\",\"seq\":6,\"type\":\"start\",\"args\":{}}");
      yes("link: a command without an expiry is refused", conn.cmdStatus("c-noexp", "failed") != null);
      pause(100L);
      check("link: none of the refused commands reached the game thread", link.pollCommand(), null);
      link.commandExecuting("c-1", "Walking to Captain Pinkfin.");
      JsonObject executing = conn.cmdStatus("c-1", "executing");
      check("link: 'executing' goes out with its message", executing == null ? null : Json.string(executing, "message"), "Walking to Captain Pinkfin.");
      conn.send(cmd("c-busy", 7L, "start", "{}", backend.now() + 30_000L));
      JsonObject busy = conn.cmdStatus("c-busy", "failed");
      check("link: a second command while one runs", busy == null ? null : Json.string(busy, "message"), "Still busy with the previous command.");
      conn.send(cmd("c-stop", 8L, "stop", "{}", backend.now() + 30_000L));
      yes("link: but stop is always accepted", conn.cmdStatus("c-stop", "received") != null);
      RemoteCommand stop = link.pollCommand();
      check("link: stop reaches the game thread", stop == null ? null : stop.type() + " " + stop.seq() + " " + stop.id(), "stop 8 c-stop");
      link.commandFailed("c-1", "Stopped.");
      link.commandCompleted("c-stop", "Already off.");
      JsonObject completed = conn.cmdStatus("c-stop", "completed");
      check("link: 'completed' goes out with its message", completed == null ? null : Json.string(completed, "message") + " " + (Json.number(completed, "ts", 0L) > 0L), "Already off. true");
      yes("link: 'failed' goes out too", conn.cmdStatus("c-1", "failed") != null);
      conn.send(cmd("c-what", 9L, "format_disk", "{}", backend.now() + 30_000L));
      JsonObject unknown = conn.cmdStatus("c-what", "failed");
      yes("link: an unknown command is refused", unknown != null && Json.string(unknown, "message").contains("does not know"));
      conn.send(cmd("c-chat-bad", 10L, "chat", "{\"text\":\"a\\nb\"}", backend.now() + 30_000L));
      yes("link: a chat text with a line break is refused", conn.cmdStatus("c-chat-bad", "failed") != null);
      conn.send(cmd("c-chat-slash", 11L, "chat", "{\"text\":\"/op me\"}", backend.now() + 30_000L));
      yes("link: a chat text starting with a slash is refused", conn.cmdStatus("c-chat-slash", "failed") != null);
      int accepted = 0;
      String lastMessage = null;
      for (int i = 0; i < 5; i++) {
         String id = "c-chat-" + i;
         conn.send(cmd(id, 12L + i, i % 2 == 0 ? "chat" : "command", "{\"text\":\"hello " + i + "\"}", backend.now() + 30_000L));
         JsonObject answer = conn.await(f -> "cmd".equals(Json.string(f, "t")) && id.equals(Json.string(f, "id")), 3000L);
         if (answer != null && "received".equals(Json.string(answer, "status"))) {
            accepted++;
            RemoteCommand chat = link.pollCommand();
            yes("link: chat " + i + " carries its text", chat != null && ("hello " + i).equals(chat.text()));
            link.commandCompleted(id, "Sent.");
            conn.cmdStatus(id, "completed");
         } else if (answer != null) {
            lastMessage = Json.string(answer, "message");
         }
      }
      check("link: chat and commands are limited to a burst of three", accepted + " " + lastMessage, "3 Too many messages in a short time. Wait a moment.");
      yes("link: the highest accepted seq is kept in the config file", eventually(() -> CloudConfig.load(config.file()).commandSeq() == 16L, 2000L));
      check("link: refused replays did not raise it wrongly", config.commandSeq(), 16L);

      // Settings.
      conn.send("{\"t\":\"settings\",\"settings\":{\"tokenRate\":\"2500\",\"forwardChat\":false,\"moneyLabel\":\"Money Made\"}}");
      yes("link: a settings frame reaches the game thread", eventually(() -> {
         CloudSettings changed = link.pollSettingsChange();
         return changed != null && plain(changed.tokenRate()).equals("2500");
      }, 3000L));
      check("link: the new settings", link.settings().forwardChat() + " " + link.settings().moneyLabel() + " " + link.settings().autoScreenshots() + " " + link.settings().screenshotIntervalSec(), "false Money Made true 1200");
      yes("link: and are stored for offline use", eventually(() -> plain(CloudConfig.load(config.file()).settings().tokenRate()).equals("2500"), 2000L));

      // Heartbeat.
      conn.send("{\"t\":\"ping\",\"ts\":12345}");
      JsonObject pong = conn.await(f -> "pong".equals(Json.string(f, "t")), 3000L);
      yes("link: a ping is answered with the same ts and the mod's time", pong != null && Json.number(pong, "ts", 0L) == 12345L && Math.abs(Json.number(pong, "now", 0L) - System.currentTimeMillis()) < 5000L);
      conn.send("{\"t\":\"something_new\",\"x\":1}");
      conn.send("not json at all");
      conn.frame(9, new byte[] {1, 2, 3});
      link.publishState(null);
      yes("link: unknown and broken messages do no harm", eventually(() -> conn.of("state").size() > states.size(), 3000L) && link.status().state() == CloudLink.State.CONNECTED);

      // Screenshot upload: the first attempt fails at the stand-in, the second works.
      backend.screenshotFailures.set(1);
      JsonObject meta = new JsonObject();
      meta.addProperty("takenAt", 1_800_000_000_000L);
      meta.addProperty("reason", "manual");
      meta.addProperty("commandId", "c-shot");
      meta.addProperty("status", "fishing");
      meta.addProperty("island", "Sakura Island ❀");
      meta.addProperty("sessionSec", 9258);
      meta.addProperty("money", "15840000");
      meta.addProperty("tokens", "248500");
      long callStarted = System.nanoTime();
      CompletableFuture<CloudLink.ScreenshotResult> uploading = link.uploadScreenshot(gradient(1920, 1080), 1920, 1080, meta);
      long callTook = (System.nanoTime() - callStarted) / 1_000_000L;
      yes("link: the upload call returns at once (" + callTook + " ms)", callTook < 100L);
      CloudLink.ScreenshotResult shot = get(uploading);
      List<HttpSeen> uploads = backend.requests("/api/device/screenshots");
      check("link: the upload succeeds on the second attempt", shot.ok() + " " + uploads.size(), "true 2");
      HttpSeen upload = uploads.get(1);
      check("link: upload headers", upload.headers().get("authorization").equals("Bearer " + TOKEN) + " " + upload.headers().get("content-type") + " " + CloudConfig.isUuid(upload.headers().get("x-screenshot-id")), "true image/jpeg true");
      check("link: both attempts carry the same screenshot id", uploads.get(0).headers().get("x-screenshot-id"), upload.headers().get("x-screenshot-id"));
      check("link: the result carries the id", shot.id(), upload.headers().get("x-screenshot-id"));
      String metaHeader = upload.headers().get("x-screenshot-meta");
      yes("link: the metadata is base64url without padding", !metaHeader.contains("=") && !metaHeader.contains("+") && !metaHeader.contains("/"));
      JsonObject sentMeta = Json.object(new String(Base64.getUrlDecoder().decode(metaHeader), StandardCharsets.UTF_8));
      check("link: the metadata", Json.number(sentMeta, "takenAt", 0L) + " " + Json.string(sentMeta, "reason") + " " + Json.string(sentMeta, "commandId") + " " + Json.string(sentMeta, "status") + " " + Json.string(sentMeta, "island") + " "
         + Json.number(sentMeta, "sessionSec", 0L) + " " + Json.string(sentMeta, "money") + " " + Json.string(sentMeta, "tokens") + " " + Json.number(sentMeta, "width", 0L) + "x" + Json.number(sentMeta, "height", 0L),
         "1800000000000 manual c-shot fishing Sakura Island ❀ 9258 15840000 248500 1280x720");
      java.awt.image.BufferedImage uploaded = javax.imageio.ImageIO.read(new ByteArrayInputStream(upload.body()));
      check("link: the body is the JPEG, scaled", (upload.body()[0] & 0xFF) + " " + (upload.body()[1] & 0xFF) + " " + uploaded.getWidth() + "x" + uploaded.getHeight(), "255 216 1280x720");
      backend.screenshotFailures.set(10);
      shot = get(link.uploadScreenshot(gradient(64, 64), 64, 64, meta));
      check("link: three failed attempts and it gives up", shot.ok() + " " + (backend.requests("/api/device/screenshots").size() - 2) + " " + shot.message().contains("3 attempts"), "false 3 true");
      backend.screenshotFailures.set(0);
      shot = get(link.uploadScreenshot(new int[4], 100, 100, meta));
      check("link: bad pixels fail without a request and without throwing", shot.ok() + " " + backend.requests("/api/device/screenshots").size(), "false 5");

      yes("link: the mod pings when it has sent nothing for a while", eventually(() -> !conn.of("ping").isEmpty(), 3000L));
      yes("link: no frame broke the protocol", conn.of("protocol-error").isEmpty());
      yes("link: toString shows no token", !link.toString().contains(TOKEN) && !link.status().toString().contains(TOKEN) && !config.toString().contains(TOKEN));

      // Unpair.
      result = get(link.unpair());
      List<HttpSeen> unpairs = backend.requests("/api/device/unpair");
      check("link: unpairing tells the backend", result.ok() + " " + result.message() + " " + unpairs.size() + " " + unpairs.get(0).headers().get("authorization").equals("Bearer " + TOKEN), "true Unpaired. 1 true");
      check("link: and forgets the token", config.paired() + " " + config.revoked(), "false false");
      yes("link: the status is 'not paired'", eventually(() -> link.status().state() == CloudLink.State.NOT_PAIRED, 2000L));
      yes("link: the token is gone from the file", eventually(() -> {
         try {
            return !Files.readString(config.file()).contains(TOKEN);
         } catch (IOException e) {
            return false;
         }
      }, 2000L));
      yes("link: the socket was closed by the mod", eventually(() -> conn.gone, 3000L));
      shot = get(link.uploadScreenshot(gradient(64, 64), 64, 64, meta));
      check("link: no uploads without a pairing", shot.ok(), false);
      link.close(2000L);
      link.close(2000L);
      check("link: closed links take calls without throwing", link.event("chat", data("a", "b")) + " " + link.pollCommand() + " " + get(link.pair("K7QM-2XPD", "x")).ok(), "0 null false");
      backend.stop();
   }

   // ---------------------------------------------------------------- The link: outages

   static void linkResendAndReconnect() throws Exception {
      StandIn backend = new StandIn();
      backend.autoAck = false;
      backend.start(0);
      int port = backend.port;
      Path folder = dir("link-outage");
      CloudConfig config = pairedConfig(folder, port);
      EventBuffer buffer = EventBuffer.open(folder.resolve(EventBuffer.FILE_NAME));
      CloudLink link = new CloudLink(config, buffer, "1.15.0", "0b0e8a52-58a5-4c3c-9d0e-3c8f0c8f7a10", fast());
      link.start();
      Conn first = backend.conn(1, 5000L);
      yes("outage: connects with the stored token", first != null && eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 3000L));
      link.event("sample", data("n", "1"));
      link.event("chat", data("n", "2"));
      link.event("activity", data("n", "3"));
      yes("outage: events are sent", eventually(() -> eventSeqs(first).equals(List.of(1L, 2L, 3L)), 3000L));
      pause(200L);
      check("outage: without an ack they stay buffered and are not sent twice on the same connection", buffer.size() + " " + eventSeqs(first), "3 [1, 2, 3]");
      first.kill();
      Conn second = backend.conn(2, 5000L);
      yes("outage: the link reconnects after a dropped connection", second != null);
      JsonObject hello = second.await(f -> "hello".equals(Json.string(f, "t")), 3000L);
      check("outage: hello says how many events wait", hello == null ? -1L : Json.number(hello, "buffered", -1L), 3L);
      yes("outage: unacknowledged events are sent again, oldest first", eventually(() -> eventSeqs(second).equals(List.of(1L, 2L, 3L)), 3000L));
      second.send("{\"t\":\"ack\",\"seq\":2}");
      yes("outage: an ack removes up to its seq", eventually(() -> buffer.size() == 1, 3000L));
      second.send("{\"t\":\"ack\",\"seq\":999}");
      yes("outage: and the rest with the next ack", eventually(() -> buffer.size() == 0, 3000L));
      long kept = link.event("sample", data("n", "4"));
      yes("outage: an ack never covers what was not sent yet", eventually(() -> eventSeqs(second).contains(kept), 3000L) && buffer.size() == 1);
      second.send("{\"t\":\"ack\",\"seq\":" + kept + "}");
      yes("outage: the buffer is empty", eventually(() -> buffer.size() == 0, 3000L));
      second.kill();
      Conn third = backend.conn(3, 5000L);
      yes("outage: reconnects again", third != null && third.await(f -> "state".equals(Json.string(f, "t")) || "ping".equals(Json.string(f, "t")), 3000L) != null);
      pause(300L);
      check("outage: acknowledged events are not sent again", eventSeqs(third), List.of());

      // The backend goes away.
      backend.autoAck = true;
      backend.stop();
      yes("outage: with the backend gone the link is offline", eventually(() -> link.status().state() == CloudLink.State.OFFLINE, 5000L));
      CloudLink.Status offline = link.status();
      yes("outage: the status says why and when the next try is (" + offline.text(System.currentTimeMillis()) + ")",
         offline.lastError() != null && offline.retryAt() > 0L && offline.text(System.currentTimeMillis()).startsWith("Offline, next try in "));
      boolean threw = false;
      long a = 0L;
      long b = 0L;
      try {
         a = link.event("activity", data("kind", "mc_disconnected"));
         b = link.event("sample", data("money", "7"));
         JsonObject state = new JsonObject();
         state.addProperty("inWorld", false);
         link.publishState(state);
         link.commandCompleted("nothing", "x");
         link.pollCommand();
         link.pollSettingsChange();
      } catch (RuntimeException e) {
         threw = true;
      }
      check("outage: nothing throws into the caller and the events are kept", threw + " " + (a > 0L) + " " + (b == a + 1L) + " " + buffer.size(), "false true true 2");
      pause(700L);
      yes("outage: it keeps trying, with pauses", link.status().state() == CloudLink.State.OFFLINE || link.status().state() == CloudLink.State.CONNECTING);
      check("outage: the events are still there", buffer.size(), 2);
      int before = backend.conns.size();
      backend.start(port);
      Conn back = backend.conn(before + 1, 8000L);
      yes("outage: the link reconnects when the backend is back", back != null && eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 3000L));
      long wantedA = a;
      long wantedB = b;
      yes("outage: and delivers what it kept", eventually(() -> eventSeqs(back).equals(List.of(wantedA, wantedB)) && buffer.size() == 0, 3000L));
      check("outage: the status is clean again", link.status().lastError() + " " + link.status().retryAt(), "null 0");

      // The same device connects elsewhere: 4409.
      back.close(4409);
      Conn afterReplace = backend.conn(before + 2, 5000L);
      yes("outage: after close code 4409 the link reconnects", afterReplace != null && eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 3000L));
      check("outage: and keeps its token", config.paired(), true);

      // A backend that stops talking.
      backend.autoPong = false;
      int silentFrom = backend.conns.size();
      yes("outage: a silent backend is given up and dialled again", eventually(() -> backend.conns.size() > silentFrom, 6000L));
      backend.autoPong = true;
      yes("outage: and the link recovers", eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 5000L));

      // Restart of the mod with events waiting.
      backend.autoAck = false;
      long waiting = link.event("session", data("sessionId", "s"));
      yes("outage: an event is sent but not acknowledged", eventually(() -> backend.conns.stream().anyMatch(c -> eventSeqs(c).contains(waiting)), 3000L));
      link.close(3000L);
      yes("outage: closing the link closes the socket", eventually(() -> backend.conns.get(backend.conns.size() - 1).gone, 3000L));
      EventBuffer reopened = EventBuffer.open(folder.resolve(EventBuffer.FILE_NAME));
      check("outage: after a restart the unacknowledged event is still buffered", seqs(reopened.peek(100, 1 << 20)) + " " + reopened.installId().equals(buffer.installId()), "[" + waiting + "] true");
      CloudConfig reloaded = CloudConfig.load(config.file());
      CloudLink second2 = new CloudLink(reloaded, reopened, "1.15.0", "0b0e8a52-58a5-4c3c-9d0e-3c8f0c8f7a10", fast());
      int connsBefore = backend.conns.size();
      backend.autoAck = true;
      second2.start();
      Conn restarted = backend.conn(connsBefore + 1, 5000L);
      yes("outage: the restarted mod sends it again", restarted != null && eventually(() -> eventSeqs(restarted).equals(List.of(waiting)) && reopened.size() == 0, 3000L));
      check("outage: and numbers new events after it", second2.event("chat", data("a", "b")), waiting + 1L);
      second2.stop();
      yes("outage: stop closes the connection", eventually(() -> restarted.gone && second2.status().state() == CloudLink.State.DISABLED, 3000L));
      check("outage: stop closes it with a normal close frame", restarted.closeCodeFromMod, 1000);
      second2.start();
      yes("outage: start connects again", backend.conn(connsBefore + 2, 5000L) != null);
      second2.close(2000L);
      backend.stop();
      yes("outage: no frame broke the protocol", backend.conns.stream().allMatch(c -> c.of("protocol-error").isEmpty()));
   }

   // ---------------------------------------------------------------- The link: access revoked

   static void linkRevoked() throws Exception {
      // Close code 4401 on an open socket.
      StandIn backend = new StandIn();
      backend.start(0);
      Path folder = dir("link-revoked");
      CloudConfig config = pairedConfig(folder, backend.port);
      EventBuffer buffer = EventBuffer.open(folder.resolve(EventBuffer.FILE_NAME));
      CloudLink link = new CloudLink(config, buffer, "1.15.0", "0b0e8a52-58a5-4c3c-9d0e-3c8f0c8f7a10", fast());
      backend.autoAck = false;
      link.start();
      Conn conn = backend.conn(1, 5000L);
      yes("revoked: connected first", conn != null && eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 3000L));
      link.event("chat", data("text", "private"));
      eventually(() -> buffer.size() == 1, 1000L);
      conn.close(4401);
      yes("revoked: close code 4401 gives the status 'revoked'", eventually(() -> link.status().state() == CloudLink.State.REVOKED, 3000L));
      check("revoked: the token is forgotten", config.paired() + " " + config.revoked() + " " + (config.token() == null), "false true true");
      yes("revoked: also in the file", eventually(() -> {
         try {
            return !Files.readString(config.file()).contains(TOKEN);
         } catch (IOException e) {
            return false;
         }
      }, 2000L));
      check("revoked: the status text", link.status().text(System.currentTimeMillis()), "Access revoked");
      int upgrades = backend.upgrades.get();
      pause(600L);
      check("revoked: the link stops reconnecting", backend.upgrades.get(), upgrades);
      check("revoked: waiting events are dropped and none are collected", buffer.size() + " " + link.event("chat", data("text", "later")), "0 0");
      check("revoked: it survives a restart of the mod", CloudConfig.load(config.file()).revoked(), true);
      // Pairing again brings it back.
      CloudLink.Result result = get(link.pair("K7QM-2XPD", "Gaming PC"));
      yes("revoked: pairing again connects again", result.ok() && backend.conn(2, 5000L) != null && eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 3000L));
      check("revoked: the revoked mark is gone", config.revoked(), false);
      link.close(2000L);
      backend.stop();

      // HTTP 401 on the upgrade request.
      StandIn strict = new StandIn();
      strict.refuseUpgrade = true;
      strict.start(0);
      Path folder2 = dir("link-revoked-401");
      CloudConfig config2 = pairedConfig(folder2, strict.port);
      CloudLink link2 = new CloudLink(config2, EventBuffer.open(folder2.resolve(EventBuffer.FILE_NAME)), "1.15.0", "t", fast());
      link2.start();
      yes("revoked: HTTP 401 on the upgrade means the same", eventually(() -> link2.status().state() == CloudLink.State.REVOKED, 5000L));
      check("revoked: token forgotten after 401", config2.paired(), false);
      int tries = strict.upgrades.get();
      pause(500L);
      check("revoked: one try, no more", strict.upgrades.get() + " " + tries, "1 1");
      link2.close(2000L);
      strict.stop();

      // 401 on a screenshot upload.
      StandIn uploads = new StandIn();
      uploads.start(0);
      Path folder3 = dir("link-revoked-upload");
      CloudConfig config3 = pairedConfig(folder3, uploads.port);
      CloudLink link3 = new CloudLink(config3, EventBuffer.open(folder3.resolve(EventBuffer.FILE_NAME)), "1.15.0", "t", fast());
      link3.start();
      yes("revoked: (upload) connected first", eventually(() -> link3.status().state() == CloudLink.State.CONNECTED, 5000L));
      uploads.token = "another-token-the-mod-does-not-have";
      CloudLink.ScreenshotResult shot = get(link3.uploadScreenshot(gradient(64, 64), 64, 64, new JsonObject()));
      check("revoked: a 401 on an upload is not retried", shot.ok() + " " + uploads.requests("/api/device/screenshots").size(), "false 1");
      yes("revoked: and marks the device revoked", eventually(() -> link3.status().state() == CloudLink.State.REVOKED && !config3.paired(), 3000L));
      link3.close(2000L);
      uploads.stop();
   }

   // ---------------------------------------------------------------- The link: nothing there, switched off

   static void linkUnreachableAndDisabled() throws Exception {
      int deadPort;
      try (ServerSocket probe = new ServerSocket()) {
         probe.bind(new InetSocketAddress("127.0.0.1", 0));
         deadPort = probe.getLocalPort();
      }
      Path folder = dir("link-unreachable");
      CloudConfig config = pairedConfig(folder, deadPort);
      EventBuffer buffer = EventBuffer.open(folder.resolve(EventBuffer.FILE_NAME));
      CloudLink link = new CloudLink(config, buffer, "1.15.0", "t", fast());
      check("not started: the link says so", link.isStarted(), false);
      CloudLink.ScreenshotResult early = get(link.uploadScreenshot(gradient(64, 64), 64, 64, new JsonObject()));
      check("not started: an upload is refused at once, paired or not", early.ok() + " " + early.message(), "false The website connection is not set up.");
      boolean threw = false;
      long seq = 0L;
      try {
         link.start();
         seq = link.event("sample", data("money", "1"));
         link.publishState(new JsonObject());
      } catch (RuntimeException e) {
         threw = true;
      }
      yes("unreachable: the link is offline", eventually(() -> link.status().state() == CloudLink.State.OFFLINE, 5000L));
      check("unreachable: the reason in plain words", link.status().lastError(), "The backend cannot be reached.");
      check("unreachable: the link is started", link.isStarted(), true);
      check("unreachable: nothing was thrown and the event is kept", threw + " " + seq + " " + buffer.size(), "false 1 1");
      CloudLink.ScreenshotResult shot = get(link.uploadScreenshot(gradient(64, 64), 64, 64, new JsonObject()));
      check("unreachable: an upload fails after its attempts, in words", shot.ok() + " " + shot.message(), "false The upload failed after 3 attempts. The backend cannot be reached.");
      link.stop();
      CloudLink.ScreenshotResult stopped = get(link.uploadScreenshot(gradient(64, 64), 64, 64, new JsonObject()));
      check("disconnected by hand: the link is stopped and an upload is refused", link.isStarted() + " " + stopped.ok() + " " + stopped.message(),
         "false false The website connection is not set up.");
      link.start();
      yes("unreachable: the event reaches the disk all the same", eventually(() -> {
         try {
            return Files.readString(folder.resolve(EventBuffer.FILE_NAME)).contains("\"money\":\"1\"");
         } catch (IOException e) {
            return false;
         }
      }, 2000L));
      CloudLink.Result unpaired = get(link.unpair());
      yes("unreachable: unpairing still works here and says the backend was not told", unpaired.ok() && unpaired.message().contains("could not be told") && !config.paired());
      link.close(2000L);

      StandIn backend = new StandIn();
      backend.start(0);
      Path folder2 = dir("link-disabled");
      Path file = folder2.resolve(CloudConfig.FILE_NAME);
      Files.writeString(file, "{\"enabled\":false,\"backendUrl\":\"http://127.0.0.1:" + backend.port + "\",\"token\":\"" + TOKEN + "\"}");
      CloudConfig off = CloudConfig.load(file);
      EventBuffer offBuffer = EventBuffer.open(folder2.resolve(EventBuffer.FILE_NAME));
      CloudLink offLink = new CloudLink(off, offBuffer, "1.15.0", "t", fast());
      offLink.start();
      pause(400L);
      check("disabled: no connection is made", offLink.status().state() + " " + backend.upgrades.get(), "DISABLED 0");
      check("disabled: no events are collected", offLink.event("chat", data("text", "x")) + " " + offBuffer.size(), "0 0");
      offLink.setEnabled(true);
      yes("disabled: switching on connects", backend.conn(1, 5000L) != null && eventually(() -> offLink.status().state() == CloudLink.State.CONNECTED, 3000L));
      offLink.setEnabled(false);
      yes("disabled: switching off disconnects", eventually(() -> backend.conns.get(0).gone && offLink.status().state() == CloudLink.State.DISABLED, 3000L));
      yes("disabled: the switch is saved", eventually(() -> !CloudConfig.load(file).enabled(), 2000L));
      check("disabled: the token is kept for later", off.paired(), true);
      // A dashboard command's setting, applied on the mod's side while offline.
      offLink.pollSettingsChange();
      JsonObject shots = new JsonObject();
      shots.addProperty("autoScreenshots", false);
      shots.addProperty("screenshotIntervalSec", 300);
      offLink.applySettings(shots);
      CloudSettings applied = offLink.pollSettingsChange();
      check("local settings: applied and offered once", applied != null && offLink.pollSettingsChange() == null, true);
      check("local settings: the values", applied == null ? null : applied.autoScreenshots() + " " + applied.screenshotIntervalSec(), "false 300");
      offLink.applySettings(shots);
      check("local settings: the same again changes nothing", offLink.pollSettingsChange(), null);
      yes("local settings: saved for later", eventually(() -> {
         CloudSettings saved = CloudConfig.load(file).settings();
         return !saved.autoScreenshots() && saved.screenshotIntervalSec() == 300;
      }, 2000L));
      offLink.applySettings(null);
      offLink.close(2000L);
      backend.stop();

      // A backend that never pings by itself while the mod has plenty to send: the mod asks.
      StandIn quiet = new StandIn();
      quiet.start(0);
      Path folder3 = dir("link-quiet");
      CloudLink.Timing timing = fast();
      timing.stateMaxMs = 100L;
      timing.stateMinMs = 50L;
      CloudLink quietLink = new CloudLink(pairedConfig(folder3, quiet.port), EventBuffer.open(folder3.resolve(EventBuffer.FILE_NAME)), "1.15.0", "t", timing);
      quietLink.publishState(new JsonObject());
      quietLink.start();
      Conn only = quiet.conn(1, 5000L);
      pause(3200L);
      check("quiet backend: the connection is kept while pongs come back", quiet.conns.size() + " " + quietLink.status().state() + " " + (only != null && !only.of("ping").isEmpty()), "1 CONNECTED true");
      yes("quiet backend: the state kept flowing meanwhile", only != null && only.of("state").size() > 15);
      quietLink.close(2000L);
      quiet.stop();

      Path folder4 = dir("link-bad-token");
      Path badToken = folder4.resolve(CloudConfig.FILE_NAME);
      Files.writeString(badToken, "{\"enabled\":true,\"backendUrl\":\"https://example.org\",\"token\":\"line one\\nline two is long enough\"}");
      CloudConfig bad = CloudConfig.load(badToken);
      check("config: a token that could not go into a header is not used", bad.paired(), false);
   }

   // ---------------------------------------------------------------- The link: frames the backend chokes on

   static void linkStubbornFrames() throws Exception {
      StandIn backend = new StandIn();
      backend.breakOnEventsOver = 2;
      backend.start(0);
      Path folder = dir("link-stubborn");
      CloudConfig config = pairedConfig(folder, backend.port);
      EventBuffer buffer = EventBuffer.open(folder.resolve(EventBuffer.FILE_NAME));
      CloudLink link = new CloudLink(config, buffer, "1.15.0", "t", fast());
      for (int i = 1; i <= 9; i++) {
         link.event("sample", data("n", "" + i));
      }
      link.start();
      yes("stubborn: a backend that breaks on large frames still gets every event", eventually(() -> buffer.size() == 0, 30_000L));
      List<Long> delivered = new ArrayList<>();
      for (Conn conn : backend.conns) {
         for (JsonObject frame : conn.of("events")) {
            if (frame.getAsJsonArray("events").size() <= 2) {
               for (JsonElement event : frame.getAsJsonArray("events")) {
                  delivered.add(Json.number(event.getAsJsonObject(), "seq", 0L));
               }
            }
         }
      }
      check("stubborn: in smaller frames, each event once, in order", delivered, List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L));
      yes("stubborn: after several connections (" + backend.conns.size() + ")", backend.conns.size() >= 4);

      backend.breakOnEventsOver = Integer.MAX_VALUE;
      backend.breakOnText = "poison";
      link.event("chat", data("text", "before"));
      long poison = link.event("chat", data("text", "poison"));
      long after = link.event("chat", data("text", "after"));
      yes("stubborn: one event the backend cannot take does not block the rest", eventually(() -> buffer.size() == 0, 30_000L));
      yes("stubborn: the event after it arrived", backend.conns.stream().anyMatch(c -> !c.gone && eventSeqs(c).contains(after)) || backend.conns.stream().anyMatch(c -> eventSeqs(c).equals(List.of(after))));
      yes("stubborn: giving the event up is logged", LOG.stream().anyMatch(l -> l.contains("Event " + poison + " could not be delivered")));
      yes("stubborn: the link is connected afterwards", eventually(() -> link.status().state() == CloudLink.State.CONNECTED, 5000L));
      link.close(2000L);
      backend.stop();
   }

   // ---------------------------------------------------------------- Secrets

   static void secrets() {
      List<String> lines;
      synchronized (LOG) {
         lines = new ArrayList<>(LOG);
      }
      yes("secrets: the link wrote log lines (" + lines.size() + ")", lines.size() >= 5);
      yes("secrets: a connection was logged", lines.stream().anyMatch(l -> l.contains("Connected to the backend")));
      check("secrets: the token is in no log line", lines.stream().filter(l -> l.contains(TOKEN)).count(), 0L);
      check("secrets: no part of an Authorization header either", lines.stream().filter(l -> l.contains("Bearer ")).count(), 0L);
      check("secrets: the log scrubs a token even when handed one", CloudLog.scrub("header was Bearer " + TOKEN + "!"), "header was Bearer ***!");
      check("secrets: an exception's text is scrubbed", CloudLog.describe(new IOException("bad " + TOKEN)), "IOException: bad ***");
      CloudLog.warn("someone logged " + TOKEN + " by mistake");
      synchronized (LOG) {
         check("secrets: a careless log line is scrubbed on its way out", LOG.get(LOG.size() - 1), "WARN someone logged *** by mistake");
      }
   }
}
