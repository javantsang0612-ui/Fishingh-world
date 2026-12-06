package io.github.worldautofish.cloud;

import com.google.gson.JsonObject;
import java.math.BigDecimal;

/**
 * The settings the backend gives the mod (PROTOCOL.md, section 5). Immutable; any thread.
 *
 * @param tokenRate money per token, for the HUD's combined value; zero until the backend has said
 * @param autoScreenshots take screenshots by itself
 * @param screenshotIntervalSec seconds between automatic screenshots, 60 to 86400
 * @param forwardChat send chat lines to the backend
 * @param earningsSource "scoreboard" or "chat"
 * @param moneyLabel text the scoreboard's money line contains; empty: find it automatically
 * @param tokenLabel the same for tokens
 */
public record CloudSettings(
   BigDecimal tokenRate, boolean autoScreenshots, int screenshotIntervalSec, boolean forwardChat, String earningsSource, String moneyLabel, String tokenLabel) {
   public static final String SOURCE_SCOREBOARD = "scoreboard";
   public static final String SOURCE_CHAT = "chat";
   public static final int MIN_INTERVAL_SEC = 60;
   public static final int MAX_INTERVAL_SEC = 86_400;
   /** What holds before the backend has sent anything: screenshots every 20 minutes, chat forwarded, the scoreboard as the source. */
   public static final CloudSettings DEFAULTS = new CloudSettings(BigDecimal.ZERO, true, 1200, true, SOURCE_SCOREBOARD, "", "");
   private static final int MAX_LABEL = 64;

   /** Reads a settings object leniently: a field that is missing or wrong keeps its default. Null gives the defaults. */
   public static CloudSettings from(JsonObject json) {
      if (json == null) {
         return DEFAULTS;
      }
      BigDecimal rate = Amounts.parse(Json.string(json, "tokenRate"));
      if (rate == null && json.has("tokenRate") && json.get("tokenRate").isJsonPrimitive() && json.getAsJsonPrimitive("tokenRate").isNumber()) {
         rate = Amounts.parse(json.getAsJsonPrimitive("tokenRate").getAsString());
      }
      long interval = Json.number(json, "screenshotIntervalSec", DEFAULTS.screenshotIntervalSec);
      String source = Json.string(json, "earningsSource");
      return new CloudSettings(
         rate == null ? DEFAULTS.tokenRate : rate,
         Json.bool(json, "autoScreenshots", DEFAULTS.autoScreenshots),
         (int)Math.max(MIN_INTERVAL_SEC, Math.min(MAX_INTERVAL_SEC, interval)),
         Json.bool(json, "forwardChat", DEFAULTS.forwardChat),
         SOURCE_CHAT.equals(source) ? SOURCE_CHAT : SOURCE_SCOREBOARD,
         label(Json.string(json, "moneyLabel")),
         label(Json.string(json, "tokenLabel")));
   }

   private static String label(String raw) {
      String text = Amounts.clean(raw);
      return text.length() > MAX_LABEL ? text.substring(0, MAX_LABEL) : text;
   }

   /** Money plus tokens at the token rate: the HUD's combined value. Nulls count as zero. */
   public BigDecimal combined(BigDecimal money, BigDecimal tokens) {
      BigDecimal m = money == null ? BigDecimal.ZERO : money;
      BigDecimal t = tokens == null ? BigDecimal.ZERO : tokens;
      return Amounts.normal(m.add(t.multiply(this.tokenRate)));
   }
}
