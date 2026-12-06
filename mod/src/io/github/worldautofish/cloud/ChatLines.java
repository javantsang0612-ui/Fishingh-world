package io.github.worldautofish.cloud;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognises this server's own chat lines: a catch, a trawler's haul, a sale, money or tokens
 * gained, a full inventory, and the ship reaching another island. Pure functions; any thread.
 *
 * <p>Only a line that is exactly one of these messages matches. A player's chat line always
 * starts with the sender ("[100Z] ROSE name » +$5"), so it never does. Where the game tells
 * player chat and server messages apart, pass only the server messages in.
 */
public final class ChatLines {
   private static final Pattern CAUGHT = Pattern.compile("^You caught (.+)!$");
   private static final Pattern TRAWLER = Pattern.compile("^TRAWLER! Your net dragged up ([\\d,]{1,9}) catch(?:es)?[.!]?$", Pattern.CASE_INSENSITIVE);
   private static final Pattern SOLD = Pattern.compile("^Sold ([\\d,]{1,15}) fish for (\\$\\S+?)(?: \\+ (\\S+?) tokens?)?\\.?$", Pattern.CASE_INSENSITIVE);
   private static final Pattern MONEY = Pattern.compile("^\\+ ?(\\$ ?\\S+)$");
   private static final Pattern TOKENS = Pattern.compile("^\\+ ?(\\S+) tokens?$", Pattern.CASE_INSENSITIVE);
   private static final String INVENTORY_FULL = "Your inventory was full, so your catch dropped at your feet.";
   private static final Pattern DOCKED = Pattern.compile("^Captain Pinkfin has docked at ([^!]+)!(?: .*)?$");
   private static final Pattern SAILED = Pattern.compile("^While you were away, the ship sailed on to (.+?)\\.?$");
   private static final int MAX_LENGTH = 400;

   /** One recognised server message. */
   public sealed interface Line permits Caught, Trawler, Sold, MoneyGained, TokensGained, InventoryFull, IslandChanged {
   }

   /** "You caught &lt;thing&gt;!": one catch. */
   public record Caught(String thing) implements Line {
   }

   /** "TRAWLER! Your net dragged up &lt;n&gt; catches": {@code count} catches at once. */
   public record Trawler(long count) implements Line {
   }

   /** "Sold &lt;n&gt; fish for $&lt;money&gt; + &lt;tokens&gt; tokens." {@code tokens} is null when the line names none. */
   public record Sold(long count, BigDecimal money, BigDecimal tokens) implements Line {
   }

   /** "+$1,078,158,392": money gained. */
   public record MoneyGained(BigDecimal amount) implements Line {
   }

   /** "+82,172 TOKENS": tokens gained. */
   public record TokensGained(BigDecimal amount) implements Line {
   }

   /** "Your inventory was full, so your catch dropped at your feet." */
   public record InventoryFull() implements Line {
   }

   /**
    * The ship is at another island. {@code docked} is true for "Captain Pinkfin has docked at
    * &lt;Island&gt;!" and false for "While you were away, the ship sailed on to &lt;Island&gt;."
    */
   public record IslandChanged(String island, boolean docked) implements Line {
   }

   private ChatLines() {
   }

   /**
    * What a chat line is, or null when it is none of the server's messages. Formatting codes and
    * icons at either end of the line are ignored.
    *
    * <p>When one sale shows up as both a {@link Sold} line and {@link MoneyGained} /
    * {@link TokensGained} lines, feed only one kind into the profit tracker's chat gains.
    */
   public static Line parse(String raw) {
      String line = trimIcons(Amounts.clean(raw));
      if (line.isEmpty() || line.length() > MAX_LENGTH) {
         return null;
      }
      if (line.equals(INVENTORY_FULL)) {
         return new InventoryFull();
      }
      Matcher matcher = MONEY.matcher(line);
      if (matcher.matches()) {
         BigDecimal amount = Amounts.parse(matcher.group(1));
         return amount == null ? null : new MoneyGained(amount);
      }
      matcher = TOKENS.matcher(line);
      if (matcher.matches()) {
         BigDecimal amount = matcher.group(1).startsWith("$") ? null : Amounts.parse(matcher.group(1));
         return amount == null ? null : new TokensGained(amount);
      }
      matcher = SOLD.matcher(line);
      if (matcher.matches()) {
         BigDecimal count = Amounts.parse(matcher.group(1));
         BigDecimal money = Amounts.parse(matcher.group(2));
         BigDecimal tokens = matcher.group(3) == null ? null : Amounts.parse(matcher.group(3));
         if (count == null || money == null || matcher.group(3) != null && tokens == null) {
            return null;
         }
         return new Sold(count.longValue(), money, tokens);
      }
      matcher = TRAWLER.matcher(line);
      if (matcher.matches()) {
         BigDecimal count = Amounts.parse(matcher.group(1));
         return count == null || count.signum() <= 0 ? null : new Trawler(count.longValue());
      }
      matcher = CAUGHT.matcher(line);
      if (matcher.matches()) {
         return new Caught(matcher.group(1).trim());
      }
      matcher = DOCKED.matcher(line);
      if (matcher.matches()) {
         return new IslandChanged(matcher.group(1).trim(), true);
      }
      matcher = SAILED.matcher(line);
      if (matcher.matches()) {
         return new IslandChanged(matcher.group(1).trim(), false);
      }
      return null;
   }

   /** Drops icons (symbols and private glyphs, never letters, digits or ASCII) from both ends of a line. */
   private static String trimIcons(String text) {
      int start = 0;
      int end = text.length();
      while (start < end) {
         int cp = text.codePointAt(start);
         if (!icon(cp)) {
            break;
         }
         start += Character.charCount(cp);
      }
      while (end > start) {
         int cp = text.codePointBefore(end);
         if (!icon(cp)) {
            break;
         }
         end -= Character.charCount(cp);
      }
      return text.substring(start, end);
   }

   private static boolean icon(int cp) {
      if (cp == ' ') {
         return true;
      }
      int type = Character.getType(cp);
      return cp >= 0x80 && (type == Character.OTHER_SYMBOL || type == Character.PRIVATE_USE || type == Character.MODIFIER_SYMBOL);
   }
}
