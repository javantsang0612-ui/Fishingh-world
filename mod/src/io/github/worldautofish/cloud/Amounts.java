package io.github.worldautofish.cloud;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the numbers the server shows ("$1,234,567.89", "15.84M", "489.55B") and writes numbers
 * for the HUD. Pure functions; any thread.
 */
public final class Amounts {
   /** The suffixes used when writing, smallest first: thousand, million, billion, trillion, quadrillion and so on. */
   private static final String[] SUFFIXES = {"K", "M", "B", "T", "Qa", "Qi", "Sx", "Sp", "Oc", "No", "Dc"};
   /** Every suffix understood when reading, in lower case, with its power of ten. "Q" is read as "Qa". */
   private static final Map<String, Integer> POWERS = Map.ofEntries(
      Map.entry("k", 3), Map.entry("m", 6), Map.entry("b", 9), Map.entry("t", 12), Map.entry("q", 15), Map.entry("qa", 15),
      Map.entry("qi", 18), Map.entry("sx", 21), Map.entry("sp", 24), Map.entry("oc", 27), Map.entry("no", 30), Map.entry("dc", 33));
   private static final String NUMBER = "(\\d{1,3}(?:,\\d{3})+|\\d+)(\\.\\d+)?";
   private static final String SUFFIX = "(Qa|Qi|Sx|Sp|Oc|No|Dc|K|M|B|T|Q)";
   /** A text that is a number and nothing else. */
   private static final Pattern WHOLE = Pattern.compile("^\\+?\\s?(?:[$€£]\\s?)?" + NUMBER + "(?:\\s?" + SUFFIX + ")?$", Pattern.CASE_INSENSITIVE);
   /**
    * A number inside a longer text. It must not be glued to letters or other digits, and must not
    * be part of a time (12:34), a fraction (23/36), a percentage or a version (1.2.3).
    */
   private static final Pattern INSIDE = Pattern.compile(
      "(?<![\\p{L}\\p{N}#]|\\d[.,:/])(?:([$€£])\\s?)?" + NUMBER + "(?:\\s?" + SUFFIX + ")?(?![\\p{L}\\p{N}%]|[.,:/]\\d)", Pattern.CASE_INSENSITIVE);
   private static final BigDecimal COMPACT_FROM = BigDecimal.valueOf(10_000L);
   private static final int MAX_LENGTH = 80;

   /** A number found inside a line: where it is, its value, and whether a currency sign stood before it. */
   public record Found(int start, int end, BigDecimal value, boolean currency) {
   }

   private Amounts() {
   }

   /**
    * Plain text from a raw Minecraft string: section-sign formatting codes (also the hex form,
    * which is a run of such codes) are removed, styled and full-width characters become ordinary
    * ones, small capitals become capitals, invisible characters go, and runs of spaces become one
    * space. Never null.
    */
   public static String clean(String raw) {
      if (raw == null || raw.isEmpty()) {
         return "";
      }
      StringBuilder plain = new StringBuilder(raw.length());
      for (int i = 0; i < raw.length(); i++) {
         char c = raw.charAt(i);
         if (c == '§') {
            i++;
            continue;
         }
         plain.append(c);
      }
      String text = Normalizer.normalize(plain, Normalizer.Form.NFKC);
      StringBuilder out = new StringBuilder(text.length());
      boolean space = false;
      for (int i = 0; i < text.length(); ) {
         int cp = text.codePointAt(i);
         i += Character.charCount(cp);
         if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
            space = out.length() > 0;
            continue;
         }
         int type = Character.getType(cp);
         if (type == Character.FORMAT || type == Character.CONTROL || type == Character.SURROGATE || type == Character.UNASSIGNED) {
            continue;
         }
         if (space) {
            out.append(' ');
            space = false;
         }
         out.appendCodePoint(smallCapital(cp));
      }
      return out.toString();
   }

   /** Small capital letters, which servers like to use on scoreboards, as ordinary capitals. */
   private static int smallCapital(int cp) {
      return switch (cp) {
         case 0x1D00 -> 'A';
         case 0x0299 -> 'B';
         case 0x1D04 -> 'C';
         case 0x1D05 -> 'D';
         case 0x1D07 -> 'E';
         case 0xA730, 0x0493 -> 'F';
         case 0x0262 -> 'G';
         case 0x029C -> 'H';
         case 0x026A -> 'I';
         case 0x1D0A -> 'J';
         case 0x1D0B -> 'K';
         case 0x029F -> 'L';
         case 0x1D0D -> 'M';
         case 0x0274 -> 'N';
         case 0x1D0F -> 'O';
         case 0x1D18 -> 'P';
         case 0x01EB, 0xA7AF -> 'Q';
         case 0x0280 -> 'R';
         case 0xA731 -> 'S';
         case 0x1D1B -> 'T';
         case 0x1D1C -> 'U';
         case 0x1D20 -> 'V';
         case 0x1D21 -> 'W';
         case 0x028F -> 'Y';
         case 0x1D22 -> 'Z';
         default -> cp;
      };
   }

   /**
    * The amount a text shows, or null when the text is not cleanly one number. Formatting codes
    * and decorative symbols around the number are ignored; a currency sign, thousands commas, a
    * decimal part and a suffix (K, M, B, T, Q, Qa, Qi, Sx, Sp, Oc, No, Dc; any letter case, one
    * optional space before it) are understood. Negative numbers are not amounts and give null.
    */
   public static BigDecimal parse(String raw) {
      String text = trimDecoration(clean(raw));
      if (text.isEmpty() || text.length() > MAX_LENGTH) {
         return null;
      }
      Matcher matcher = WHOLE.matcher(text);
      return matcher.matches() ? value(matcher.group(1), matcher.group(2), matcher.group(3)) : null;
   }

   /** Every number inside an already cleaned line, left to right. Never null. */
   public static List<Found> find(String cleaned) {
      List<Found> found = new ArrayList<>();
      if (cleaned == null || cleaned.isEmpty()) {
         return found;
      }
      Matcher matcher = INSIDE.matcher(cleaned);
      while (matcher.find()) {
         if (matcher.end() - matcher.start() > MAX_LENGTH) {
            continue;
         }
         found.add(new Found(matcher.start(), matcher.end(), value(matcher.group(2), matcher.group(3), matcher.group(4)), matcher.group(1) != null));
      }
      return found;
   }

   /** Drops decoration (icons, arrows, bullets: anything outside ASCII that is no letter, digit or currency sign) from both ends. */
   private static String trimDecoration(String text) {
      int start = 0;
      int end = text.length();
      while (start < end) {
         int cp = text.codePointAt(start);
         if (!decoration(cp)) {
            break;
         }
         start += Character.charCount(cp);
      }
      while (end > start) {
         int cp = text.codePointBefore(end);
         if (!decoration(cp)) {
            break;
         }
         end -= Character.charCount(cp);
      }
      return text.substring(start, end);
   }

   private static boolean decoration(int cp) {
      if (cp == ' ') {
         return true;
      }
      return cp >= 0x80 && !Character.isLetterOrDigit(cp) && Character.getType(cp) != Character.CURRENCY_SYMBOL;
   }

   private static BigDecimal value(String whole, String fraction, String suffix) {
      BigDecimal value = new BigDecimal(whole.replace(",", "") + (fraction == null ? "" : fraction));
      if (suffix != null) {
         value = value.scaleByPowerOfTen(POWERS.get(suffix.toLowerCase(Locale.ROOT)));
      }
      return normal(value);
   }

   /** The same number without trailing zeros and never in exponent form, so equal amounts are {@code equals}. */
   public static BigDecimal normal(BigDecimal value) {
      if (value == null) {
         return null;
      }
      if (value.signum() == 0) {
         return BigDecimal.ZERO;
      }
      BigDecimal stripped = value.stripTrailingZeros();
      return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
   }

   /** The decimal string used in the protocol ("1505246845", "489550000000.5"); null for null. */
   public static String plain(BigDecimal value) {
      return value == null ? null : normal(value).toPlainString();
   }

   /**
    * A short form for the HUD: below ten thousand the number itself with thousands commas
    * ("1,284"), from there on two decimals at most and a suffix ("248.5K", "15.84M"). Digits
    * beyond the second decimal are cut off, not rounded up. Null gives "-".
    */
   public static String compact(BigDecimal value) {
      if (value == null) {
         return "-";
      }
      if (value.signum() < 0) {
         return "-" + compact(value.negate());
      }
      if (value.compareTo(COMPACT_FROM) < 0) {
         return grouped(value.setScale(2, RoundingMode.DOWN));
      }
      int power = value.precision() - value.scale() - 1;
      int index = Math.min(power / 3, SUFFIXES.length) - 1;
      BigDecimal mantissa = value.scaleByPowerOfTen(-(index + 1) * 3).setScale(2, RoundingMode.DOWN);
      return grouped(mantissa) + SUFFIXES[index];
   }

   /** {@link #compact} with a dollar sign in front: "$15.84M". Null gives "-". */
   public static String money(BigDecimal value) {
      if (value == null) {
         return "-";
      }
      return value.signum() < 0 ? "-$" + compact(value.negate()) : "$" + compact(value);
   }

   /** A length of time for the HUD: "02h 34m 18s". Negative counts as zero. */
   public static String duration(long seconds) {
      long s = Math.max(0L, seconds);
      return String.format(Locale.ROOT, "%02dh %02dm %02ds", s / 3600L, s / 60L % 60L, s % 60L);
   }

   private static String grouped(BigDecimal value) {
      String plain = normal(value).toPlainString();
      int dot = plain.indexOf('.');
      String whole = dot < 0 ? plain : plain.substring(0, dot);
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < whole.length(); i++) {
         if (i > 0 && (whole.length() - i) % 3 == 0) {
            out.append(',');
         }
         out.append(whole.charAt(i));
      }
      return dot < 0 ? out.toString() : out.append(plain, dot, plain.length()).toString();
   }
}
