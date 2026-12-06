package io.github.worldautofish.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the money line and the token line on the server's sidebar and reads their values.
 * Pure functions; any thread. The game side passes the sidebar's title and its lines as raw
 * strings, top to bottom.
 */
public final class ScoreboardLines {
   private static final int MAX_LINES = 40;
   private static final int MAX_LINE_LENGTH = 200;
   /** Lines about what was made or earned: the best match for money. */
   private static final Pattern EARNED = Pattern.compile("\\b(?:money\\s+made|money\\s+earned|made|earned|earnings|profits?|income)\\b");
   private static final Pattern MONEY = Pattern.compile("\\bmoney\\b");
   private static final Pattern TOKENS = Pattern.compile("\\btokens?\\b");
   /** Words that show a line is about something other than the amount itself. */
   private static final Pattern NOT_AN_AMOUNT = Pattern.compile(
      "\\b(?:multipliers?|multi|boost|boosts|booster|boosters|level|levels|lvl|rank|ranks|online|players?|time|playtime|ping|tps|per|rate)\\b|/\\s?(?:h|hr|hour|m|min|s|sec)\\b");
   /** Other things a server counts, which are not money. */
   private static final Pattern NOT_MONEY = Pattern.compile(
      "\\b(?:tokens?|gems?|crystals?|shards?|points?|xp|exp|keys?|votes?|prestige|streak|combo|kills?|deaths?|fish|caught|weight|island|ship|souls?|coins?\\s+boost)\\b");

   /**
    * What was read from the sidebar. {@code lines} are the cleaned, non-empty lines (for the
    * dashboard's settings page); {@code moneyLine} and {@code tokenLine} are the lines the values
    * come from (label and value joined when they sit on two lines), null when no line was found;
    * {@code money} and {@code tokens} are null when there is no line or it shows no number.
    */
   public record Reading(String title, List<String> lines, String moneyLine, String tokenLine, BigDecimal money, BigDecimal tokens) {
      /** The "scoreboard" part of the protocol's state snapshot. {@code source} is "scoreboard" or "chat". */
      public JsonObject toJson(String source) {
         JsonObject json = new JsonObject();
         json.addProperty("title", this.title);
         JsonArray array = new JsonArray();
         for (String line : this.lines) {
            array.add(line);
         }
         json.add("lines", array);
         json.addProperty("moneyLine", this.moneyLine);
         json.addProperty("tokenLine", this.tokenLine);
         json.addProperty("money", Amounts.plain(this.money));
         json.addProperty("tokens", Amounts.plain(this.tokens));
         json.addProperty("source", source);
         return json;
      }
   }

   /** One label with its value: a single line, or a label line joined with the value line under it. */
   private record Entry(String text, String lower, List<Amounts.Found> numbers) {
   }

   private record Pick(Entry entry, BigDecimal value) {
   }

   private ScoreboardLines() {
   }

   /**
    * Reads the sidebar. A label (from the settings) is plain text the line must contain; case and
    * formatting do not matter. With an empty label the line is found automatically: tokens on a
    * line that mentions token(s); money on a line about money made, earned, earnings or profit,
    * else on a line with the word money or a currency sign. Lines about multipliers, levels,
    * ranks, players online, times or other currencies are passed over. A value may stand after
    * its label or alone on the next line.
    *
    * <p>The line is chosen by its words alone, never by whether it shows a number right now: a
    * line that says "Loading..." gives a null value, it does not make another line stand in.
    */
   public static Reading read(String title, List<String> rawLines, String moneyLabel, String tokenLabel) {
      List<String> lines = new ArrayList<>();
      if (rawLines != null) {
         for (String raw : rawLines) {
            String line = Amounts.clean(raw);
            if (line.length() > MAX_LINE_LENGTH) {
               line = line.substring(0, MAX_LINE_LENGTH);
            }
            if (!line.isEmpty() && lines.size() < MAX_LINES) {
               lines.add(line);
            }
         }
      }
      List<Entry> entries = entries(lines);
      String wantedMoney = Amounts.clean(moneyLabel).toLowerCase(Locale.ROOT);
      String wantedTokens = Amounts.clean(tokenLabel).toLowerCase(Locale.ROOT);

      Pick tokens = wantedTokens.isEmpty() ? autoTokens(entries) : labelled(entries, wantedTokens);
      Pick money = wantedMoney.isEmpty() ? autoMoney(entries, tokens == null ? null : tokens.entry) : labelled(entries, wantedMoney);
      return new Reading(
         Amounts.clean(title), List.copyOf(lines),
         money == null ? null : money.entry.text, tokens == null ? null : tokens.entry.text,
         money == null ? null : money.value, tokens == null ? null : tokens.value);
   }

   /** Joins a label line that shows no number with a line under it that is a number and nothing else. */
   private static List<Entry> entries(List<String> lines) {
      List<Entry> entries = new ArrayList<>();
      for (int i = 0; i < lines.size(); i++) {
         String line = lines.get(i);
         List<Amounts.Found> numbers = Amounts.find(line);
         if (numbers.isEmpty() && hasLetter(line) && i + 1 < lines.size() && valueOnly(lines.get(i + 1))) {
            line = line + " " + lines.get(i + 1);
            numbers = Amounts.find(line);
            i++;
         }
         entries.add(new Entry(line, line.toLowerCase(Locale.ROOT), numbers));
      }
      return entries;
   }

   private static boolean hasLetter(String line) {
      return line.codePoints().anyMatch(Character::isLetter);
   }

   /** One number and, apart from it, no letters or digits. */
   private static boolean valueOnly(String line) {
      List<Amounts.Found> numbers = Amounts.find(line);
      if (numbers.size() != 1) {
         return false;
      }
      Amounts.Found number = numbers.get(0);
      String rest = line.substring(0, number.start()) + line.substring(number.end());
      return rest.codePoints().noneMatch(Character::isLetterOrDigit);
   }

   private static Pick labelled(List<Entry> entries, String label) {
      for (Entry entry : entries) {
         int at = entry.lower.indexOf(label);
         if (at >= 0) {
            return new Pick(entry, valueAfter(entry, at + label.length()));
         }
      }
      return null;
   }

   private static Pick autoTokens(List<Entry> entries) {
      for (Entry entry : entries) {
         Matcher matcher = TOKENS.matcher(entry.lower);
         if (matcher.find() && !NOT_AN_AMOUNT.matcher(entry.lower).find()) {
            return new Pick(entry, valueAfter(entry, matcher.end()));
         }
      }
      return null;
   }

   private static Pick autoMoney(List<Entry> entries, Entry tokenEntry) {
      Pick fallback = null;
      for (Entry entry : entries) {
         if (entry == tokenEntry || NOT_AN_AMOUNT.matcher(entry.lower).find() || NOT_MONEY.matcher(entry.lower).find()) {
            continue;
         }
         Matcher earned = EARNED.matcher(entry.lower);
         if (earned.find()) {
            return new Pick(entry, valueAfter(entry, earned.end()));
         }
         if (fallback != null) {
            continue;
         }
         Matcher money = MONEY.matcher(entry.lower);
         if (money.find()) {
            fallback = new Pick(entry, valueAfter(entry, money.end()));
            continue;
         }
         for (Amounts.Found number : entry.numbers) {
            if (number.currency()) {
               fallback = new Pick(entry, number.value());
               break;
            }
         }
      }
      return fallback;
   }

   /** The first number after the label; when none follows it, the first number of the entry; else null. */
   private static BigDecimal valueAfter(Entry entry, int from) {
      for (Amounts.Found number : entry.numbers) {
         if (number.start() >= from) {
            return number.value();
         }
      }
      return entry.numbers.isEmpty() ? null : entry.numbers.get(0).value();
   }
}
