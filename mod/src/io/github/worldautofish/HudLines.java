package io.github.worldautofish;

import io.github.worldautofish.cloud.Amounts;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * What the in-game panel shows, worked out from plain values: one {@link Row} per line, with a
 * label (a translation key) and a value (text, or a translation key). No game classes, so the
 * layout rules are tested outside the game; the HUD element only draws the rows.
 */
final class HudLines {
   static final int WHITE = 0xFFFFFF;
   static final int GRAY = 0xAAAAAA;
   static final int GREEN = 0x55FF55;
   static final int GOLD = 0xFFAA00;
   static final int AQUA = 0x55FFFF;
   static final int YELLOW = 0xFFFF55;
   static final int RED = 0xFF5555;
   static final int MONEY = 0xF2D16B;
   static final int TOKENS = 0xC792EA;

   /**
    * One row. {@code labelKey} is null in the compact layout; {@code valueKey}, when set, is a
    * translation key that replaces {@code value}.
    */
   record Row(String labelKey, String value, String valueKey, int color) {
   }

   /**
    * The figures for the panel.
    *
    * @param status the protocol status ("fishing", "off", ...)
    * @param sessionOpen whether a session is open (else the figures are the last session's, if any)
    * @param sessionSec the session's length in seconds; negative when there is no session at all
    * @param connection one of "connected", "connecting", "offline", "revoked", "unpaired", "disabled"
    */
   record Data(
      String status, boolean sessionOpen, long sessionSec, BigDecimal money, BigDecimal tokens, BigDecimal combined, BigDecimal moneyPerHour,
      BigDecimal tokensPerHour, long fish, long sold, int invUsed, int invTotal, String connection) {
   }

   private HudLines() {
   }

   static int statusColor(String status) {
      return switch (status == null ? "off" : status) {
         case "fishing" -> GREEN;
         case "selling" -> GOLD;
         case "walking", "returning", "busy" -> AQUA;
         case "paused", "retrying" -> YELLOW;
         case "error" -> RED;
         default -> GRAY;
      };
   }

   static int connectionColor(String connection) {
      return switch (connection == null ? "disabled" : connection) {
         case "connected" -> GREEN;
         case "connecting" -> YELLOW;
         case "offline" -> GOLD;
         case "revoked" -> RED;
         default -> GRAY;
      };
   }

   /** Inventory use in whole percent; 0 for an unknown inventory. */
   static int inventoryPercent(int used, int total) {
      return total <= 0 ? 0 : (int)Math.round(Math.max(0, Math.min(used, total)) * 100.0 / total);
   }

   static String session(long seconds) {
      return seconds < 0L ? "-" : Amounts.duration(seconds);
   }

   static String perHour(String amount) {
      return amount + "/h";
   }

   /** The rows for this config: expanded (label and value, one figure a row) or compact (a few joined rows, no labels). */
   static List<Row> rows(Data d, HudConfig config) {
      List<Row> rows = new ArrayList<>();
      String money = Amounts.money(d.money());
      String tokens = Amounts.compact(d.tokens());
      String combined = Amounts.money(d.combined());
      String moneyRate = perHour(Amounts.money(d.moneyPerHour()));
      String tokenRate = perHour(Amounts.compact(d.tokensPerHour()));
      String inventory = inventoryPercent(d.invUsed(), d.invTotal()) + "%";
      if (!config.compact) {
         add(rows, config, "status", new Row("world_autofish.hud.status", null, "world_autofish.status." + d.status(), statusColor(d.status())));
         add(rows, config, "session", new Row("world_autofish.hud.session", session(d.sessionSec()), null, WHITE));
         add(rows, config, "money", new Row("world_autofish.hud.money", money, null, MONEY));
         add(rows, config, "tokens", new Row("world_autofish.hud.tokens", tokens, null, TOKENS));
         add(rows, config, "combined", new Row("world_autofish.hud.combined", combined, null, WHITE));
         add(rows, config, "moneyRate", new Row("world_autofish.hud.money_rate", moneyRate, null, MONEY));
         add(rows, config, "tokenRate", new Row("world_autofish.hud.token_rate", tokenRate, null, TOKENS));
         add(rows, config, "fish", new Row("world_autofish.hud.fish", Amounts.compact(BigDecimal.valueOf(d.fish())), null, WHITE));
         add(rows, config, "sold", new Row("world_autofish.hud.sold", Amounts.compact(BigDecimal.valueOf(d.sold())), null, WHITE));
         add(rows, config, "inventory", new Row("world_autofish.hud.inventory", inventory, null, inventoryColor(d.invUsed(), d.invTotal())));
         add(rows, config, "connection", new Row("world_autofish.hud.connection", null, "world_autofish.connection." + d.connection(),
            connectionColor(d.connection())));
         return rows;
      }
      // Compact: the same figures, two to a row where they belong together.
      List<String> parts = new ArrayList<>();
      if (config.shows("status")) {
         rows.add(new Row(null, null, "world_autofish.status." + d.status(), statusColor(d.status())));
      }
      if (config.shows("session")) {
         rows.add(new Row(null, session(d.sessionSec()), null, WHITE));
      }
      join(rows, parts, config, "money", money, "tokens", tokens + " T", MONEY);
      if (config.shows("combined")) {
         rows.add(new Row(null, "= " + combined, null, WHITE));
      }
      join(rows, parts, config, "moneyRate", moneyRate, "tokenRate", tokenRate + " T", MONEY);
      join(rows, parts, config, "fish", Amounts.compact(BigDecimal.valueOf(d.fish())) + " fish", "sold",
         Amounts.compact(BigDecimal.valueOf(d.sold())) + " sold", WHITE);
      if (config.shows("inventory")) {
         rows.add(new Row(null, "Inv " + inventory, null, inventoryColor(d.invUsed(), d.invTotal())));
      }
      if (config.shows("connection")) {
         rows.add(new Row(null, null, "world_autofish.connection." + d.connection(), connectionColor(d.connection())));
      }
      return rows;
   }

   private static int inventoryColor(int used, int total) {
      int percent = inventoryPercent(used, total);
      return percent >= 90 ? RED : percent >= 75 ? GOLD : WHITE;
   }

   private static void add(List<Row> rows, HudConfig config, String line, Row row) {
      if (config.shows(line)) {
         rows.add(row);
      }
   }

   private static void join(List<Row> rows, List<String> parts, HudConfig config, String a, String aText, String b, String bText, int color) {
      parts.clear();
      if (config.shows(a)) {
         parts.add(aText);
      }
      if (config.shows(b)) {
         parts.add(bText);
      }
      if (!parts.isEmpty()) {
         rows.add(new Row(null, String.join("  ", parts), null, color));
      }
   }
}
