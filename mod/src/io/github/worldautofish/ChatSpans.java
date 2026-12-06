package io.github.worldautofish;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.worldautofish.cloud.CloudLog;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One chat line as the protocol's "chat" event carries it (PROTOCOL.md section 6): the plain text
 * and its formatted spans. The game side walks a chat component and {@link #add}s every styled
 * piece; equal neighbours are joined. No game classes here, so it is tested outside the game.
 * One instance per line, one thread.
 */
final class ChatSpans {
   /** A line is cut here; the backend's events stay small. */
   static final int MAX_TEXT = 2000;
   static final int MAX_SPANS = 80;
   private static final Pattern LEGACY_CODES = Pattern.compile("§[0-9a-fk-orA-FK-ORxX]?");
   /** user:password@ in an address. */
   private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)\\b([a-z][a-z0-9+.-]*://)[^/\\s@]+@");
   /** Bearer tokens and token-like query parameters, should any text carry one. */
   private static final Pattern TOKEN_WORDS = Pattern.compile("(?i)\\b(bearer\\s+|(?:token|key|secret|password)=)[A-Za-z0-9._~+/=-]{8,}");

   private record Style(int color, boolean bold, boolean italic, boolean underlined, boolean strikethrough, boolean obfuscated) {
   }

   private final StringBuilder text = new StringBuilder();
   private final List<StringBuilder> pieces = new ArrayList<>();
   private final List<Style> styles = new ArrayList<>();

   /**
    * Adds a piece of the line.
    *
    * @param color 0xRRGGBB, or -1 for the default colour
    */
   void add(String piece, int color, boolean bold, boolean italic, boolean underlined, boolean strikethrough, boolean obfuscated) {
      if (piece == null || piece.isEmpty() || this.text.length() >= MAX_TEXT) {
         return;
      }
      String clean = LEGACY_CODES.matcher(piece).replaceAll("").replace('\n', ' ').replace('\r', ' ');
      if (clean.isEmpty()) {
         return;
      }
      int room = MAX_TEXT - this.text.length();
      if (clean.length() > room) {
         clean = clean.substring(0, room);
      }
      this.text.append(clean);
      Style style = new Style(color < 0 ? -1 : color & 0xFFFFFF, bold, italic, underlined, strikethrough, obfuscated);
      int last = this.styles.size() - 1;
      if (last >= 0 && (this.styles.get(last).equals(style) || this.styles.size() >= MAX_SPANS)) {
         this.pieces.get(last).append(clean);
      } else {
         this.styles.add(style);
         this.pieces.add(new StringBuilder(clean));
      }
   }

   /** The plain text so far. */
   String text() {
      return this.text.toString();
   }

   /**
    * The data of a "chat" event: kind ("player", "system" or "mod"), sender (or null), text and
    * spans. Anything that looks like a secret is masked first; then the spans are one plain span
    * of the masked text, so nothing of it is left in a piece.
    */
   JsonObject toEvent(String kind, String sender) {
      String plain = this.text.toString();
      String masked = redact(plain);
      JsonObject json = new JsonObject();
      json.addProperty("kind", kind);
      json.addProperty("sender", sender == null || sender.isBlank() ? null : redact(sender));
      json.addProperty("text", masked);
      JsonArray spans = new JsonArray();
      if (!masked.equals(plain)) {
         JsonObject span = new JsonObject();
         span.addProperty("text", masked);
         spans.add(span);
      } else {
         for (int i = 0; i < this.pieces.size(); i++) {
            Style style = this.styles.get(i);
            JsonObject span = new JsonObject();
            span.addProperty("text", this.pieces.get(i).toString());
            if (style.color >= 0) {
               span.addProperty("color", String.format(Locale.ROOT, "#%06x", style.color));
            }
            if (style.bold) {
               span.addProperty("bold", true);
            }
            if (style.italic) {
               span.addProperty("italic", true);
            }
            if (style.underlined) {
               span.addProperty("underlined", true);
            }
            if (style.strikethrough) {
               span.addProperty("strikethrough", true);
            }
            if (style.obfuscated) {
               span.addProperty("obfuscated", true);
            }
            spans.add(span);
         }
      }
      json.add("spans", spans);
      return json;
   }

   /** A line of the mod's own, as a "chat" event of kind "mod" with one plain span. */
   static JsonObject modLine(String text) {
      ChatSpans line = new ChatSpans();
      line.add(text, -1, false, false, false, false, false);
      return line.toEvent("mod", null);
   }

   /**
    * The text with what must never leave the game masked: device tokens the cloud classes know
    * of, user names and passwords in addresses, bearer tokens and token-like parameters.
    */
   static String redact(String text) {
      if (text == null) {
         return null;
      }
      String out = CloudLog.scrub(text);
      out = URL_CREDENTIALS.matcher(out).replaceAll("$1***@");
      out = TOKEN_WORDS.matcher(out).replaceAll("$1***");
      return out;
   }

   @Override
   public String toString() {
      return Objects.toString(this.text);
   }
}
