package io.github.worldautofish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "I'm busy" replies while the routine runs. A private message is answered with /r; a public chat
 * line that says the player's name is answered with /msg to its sender, because /r only reaches the
 * last person who wrote privately. Plain Java: the game hands in chat text and sends what comes back.
 *
 * Limits, so it can never flood the chat or get the player kicked: one reply per person a minute,
 * at least five seconds between any two replies, at most six a minute in all. Lines that look like
 * one of these replies are never answered, so two auto-repliers cannot loop.
 */
final class AutoReply {
   /** The replies, picked at random, never the same twice in a row. */
   static final List<String> MESSAGES = List.of(
      "Dude, I'm just fishing. Can you not disturb me?",
      "Do not disturb me.",
      "Busy fishing right now, can't talk.",
      "Gone fishing. Please don't disturb me.",
      "I'm fishing, leave me be for now.",
      "Not now, I'm fishing.",
      "bro im fishing rn",
      "cant talk rn, fishing",
      "busy fishing, hmu later",
      "dude im afk fishing lol",
      "not rn bro",
      "ffs im fishing",
      "im literally just fishing man",
      "nah im fishing, later",
      "bruh im fishing, chill",
      "wtf do you want im fishing lol",
      "go away im fishing lmao",
      "busy af rn, talk later",
      "afk fishing dont bug me",
      "cant rn, on the fishing grind",
      "leave me alone im fishing lol",
      "idk man im fishing",
      "fishing rn, catch u later",
      "damn bro let me fish in peace"
   );

   static final long PER_SENDER_MS = 60_000L;
   static final long BETWEEN_MS = 5_000L;
   static final int PER_MINUTE = 6;

   enum Kind { PRIVATE, MENTION }

   record Incoming(Kind kind, String sender) {}

   private static final String NAME = "([A-Za-z0-9_]{3,16})";
   private static final String RANKS = "(?:\\[[^\\]]{0,24}\\]\\s*|\\([^)]{0,24}\\)\\s*)*";
   private static final String ARROW = "(?:->|-->|→|➜|➝|»|>>|⇒)";
   /** Up to three rank words without brackets before the name, as Pink Prison's "[MSG] SAKURA Name → You » hi". */
   private static final String PLAIN_RANKS = "(?:[^\\s\\[\\]()]{1,24}\\s+){0,3}?";
   /** "[Name -> me] hi", "[VIP] Name -> You: hi", "Name ➜ me » hi", "[MSG] SAKURA Name → You » hi" and the like. */
   private static final Pattern ARROW_PM = Pattern.compile(
      "^\\[?\\s*" + RANKS + PLAIN_RANKS + NAME + "\\s*" + ARROW + "\\s*(?:me|you)\\b\\s*\\]?\\s*[:»>]?\\s*(.*)$", Pattern.CASE_INSENSITIVE);
   /** Vanilla: "Name whispers to you: hi". */
   private static final Pattern WHISPER = Pattern.compile("^" + RANKS + NAME + " whispers to you: (.*)$", Pattern.CASE_INSENSITIVE);
   /** "From Name: hi", "[MSG] From [VIP] Name: hi". */
   private static final Pattern FROM_PM = Pattern.compile(
      "^" + RANKS + "from\\s+" + RANKS + NAME + "\\s*[:»>]\\s*(.*)$", Pattern.CASE_INSENSITIVE);
   /** A public chat line the server formats itself: "[Rank] Name: text", "Name » text". */
   private static final Pattern PUBLIC = Pattern.compile("^" + RANKS + "(?:[^A-Za-z0-9_\\[(]{0,3}\\s*)?" + NAME + "\\s*(?::|»|>)\\s+(.*)$");

   /** On or off (the F12 screen's switch); kept in config/world_autofish/autoreply.txt. On by default. */
   private static volatile boolean enabled = true;
   private static Path file;

   static boolean enabled() {
      return enabled;
   }

   static void load(Path configDir) {
      file = configDir.resolve("world_autofish").resolve("autoreply.txt");
      try {
         if (Files.isRegularFile(file)) {
            enabled = !Files.readString(file, StandardCharsets.UTF_8).strip().equalsIgnoreCase("off");
         }
      } catch (IOException | RuntimeException e) {
         enabled = true;
      }
   }

   static void setEnabled(boolean on) {
      enabled = on;
      Path f = file;
      if (f == null) {
         return;
      }
      try {
         Files.createDirectories(f.getParent());
         Files.writeString(f, on ? "on" : "off", StandardCharsets.UTF_8);
      } catch (IOException | RuntimeException e) {
         // Kept for this run only.
      }
   }

   private final Map<String, Long> lastPerSender = new HashMap<>();
   private final long[] recent = new long[PER_MINUTE];
   private long lastReplyAt = Long.MIN_VALUE / 2;
   private int lastMessage = -1;

   /**
    * What a chat line is, for a player called {@code me}: a private message to them, a public line
    * that names them, or neither (null). {@code sender} is the sender the game itself reported for
    * a signed player message, or null for a line the server sent as plain text; {@code whisper}
    * says the game marked a signed message as a private one sent to this player.
    */
   static Incoming classify(String line, String sender, boolean whisper, String me) {
      if (line == null || me == null || me.isBlank()) {
         return null;
      }
      String text = line.strip();
      if (sender != null && whisper) {
         return sender.equalsIgnoreCase(me) || isOwnReply(text) ? null : new Incoming(Kind.PRIVATE, sender);
      }
      if (sender == null) {
         for (Pattern p : new Pattern[]{ARROW_PM, WHISPER, FROM_PM}) {
            Matcher m = p.matcher(text);
            if (m.matches()) {
               String from = m.group(1);
               return from.equalsIgnoreCase(me) || isOwnReply(m.group(2)) ? null : new Incoming(Kind.PRIVATE, from);
            }
         }
         Matcher m = PUBLIC.matcher(text);
         if (!m.matches()) {
            return null;
         }
         sender = m.group(1);
         text = m.group(2);
      }
      if (sender.equalsIgnoreCase(me) || isOwnReply(text) || !names(text, me)) {
         return null;
      }
      return new Incoming(Kind.MENTION, sender);
   }

   /** The name as a whole word, any letter case ("hey Sunny!" yes, "Sunnyside" no). */
   static boolean names(String text, String me) {
      Pattern word = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(me) + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
      return word.matcher(text).find();
   }

   /** One of these replies (someone else's auto-reply, or ours echoed back): never answered. */
   static boolean isOwnReply(String text) {
      String t = text.strip().toLowerCase(Locale.ROOT);
      for (String m : MESSAGES) {
         if (t.contains(m.toLowerCase(Locale.ROOT))) {
            return true;
         }
      }
      return false;
   }

   /**
    * The command to send (without the slash), or null when this line gets no reply or a limit says
    * wait. {@code random} picks the message (0 inclusive to 1 exclusive).
    */
   String reply(Incoming in, long now, double random) {
      if (in == null) {
         return null;
      }
      String key = in.sender().toLowerCase(Locale.ROOT);
      Long last = this.lastPerSender.get(key);
      if (last != null && now - last < PER_SENDER_MS || now - this.lastReplyAt < BETWEEN_MS) {
         return null;
      }
      int inMinute = 0;
      for (long t : this.recent) {
         if (t != 0L && now - t < 60_000L) {
            inMinute++;
         }
      }
      if (inMinute >= PER_MINUTE) {
         return null;
      }
      int pick = (int)(Math.max(0.0, Math.min(0.999999, random)) * MESSAGES.size());
      if (pick == this.lastMessage) {
         pick = (pick + 1) % MESSAGES.size();
      }
      this.lastMessage = pick;
      this.lastPerSender.put(key, now);
      this.lastPerSender.values().removeIf(t -> now - t > 10 * PER_SENDER_MS);
      this.lastReplyAt = now;
      int oldest = 0;
      for (int i = 1; i < this.recent.length; i++) {
         if (this.recent[i] < this.recent[oldest]) {
            oldest = i;
         }
      }
      this.recent[oldest] = now;
      String text = MESSAGES.get(pick);
      return in.kind() == Kind.PRIVATE ? "r " + text : "msg " + in.sender() + " " + text;
   }
}
