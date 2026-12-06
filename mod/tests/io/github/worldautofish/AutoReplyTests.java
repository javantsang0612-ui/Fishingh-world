package io.github.worldautofish;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/** Offline checks for the "I'm busy" auto-reply. No game classes. */
public final class AutoReplyTests {
   private static int checks;
   private static int failures;

   private static void check(String name, Object actual, Object expected) {
      checks++;
      if (!Objects.equals(actual, expected)) {
         failures++;
         System.out.println("FAIL " + name + " -> " + actual + " (wanted " + expected + ")");
      }
   }

   private static AutoReply.Incoming pm(String from) {
      return new AutoReply.Incoming(AutoReply.Kind.PRIVATE, from);
   }

   private static AutoReply.Incoming mention(String from) {
      return new AutoReply.Incoming(AutoReply.Kind.MENTION, from);
   }

   public static void main(String[] args) {
      String me = "Sunny_72";

      // Private messages in the usual server formats.
      check("essentials: [Name -> me]", AutoReply.classify("[Bob123 -> me] hey you there?", null, false, me), pm("Bob123"));
      check("rank before the name", AutoReply.classify("[VIP] Bob123 -> You: hi", null, false, me), pm("Bob123"));
      check("arrow symbol", AutoReply.classify("Bob123 ➜ me » sell me fish", null, false, me), pm("Bob123"));
      check("bracketed with ranks", AutoReply.classify("[[Mod] Bob123 → me] yo", null, false, me), pm("Bob123"));
      check("vanilla whisper text", AutoReply.classify("Bob123 whispers to you: hello", null, false, me), pm("Bob123"));
      check("From Name:", AutoReply.classify("From Bob123: hello", null, false, me), pm("Bob123"));
      check("[MSG] From [VIP] Name:", AutoReply.classify("[MSG] From [VIP] Bob123: hello", null, false, me), pm("Bob123"));
      // Pink Prison, from a screenshot: a rank word without brackets.
      check("pink prison: [MSG] SAKURA Name → You » text",
         AutoReply.classify("[MSG] SAKURA Calebowns → You » yo you selling tokens?", null, false, me), pm("Calebowns"));
      check("pink prison: no rank", AutoReply.classify("[MSG] Calebowns → You » hi", null, false, me), pm("Calebowns"));
      check("pink prison: two rank words", AutoReply.classify("[MSG] ✦ VIP+ Calebowns → You » hi", null, false, me), pm("Calebowns"));
      check("pink prison: my own message out", AutoReply.classify("[MSG] You → SAKURA Calebowns » hi", null, false, me), null);
      check("pink prison: my own reply out", AutoReply.classify("[MSG] You → Calebowns » bro im fishing rn", null, false, me), null);
      check("pink prison: reply command", new AutoReply().reply(AutoReply.classify("[MSG] SAKURA Calebowns → You » yo", null, false, me), 1L, 0.0),
         "r " + AutoReply.MESSAGES.get(0));
      // Server font glyphs, small capitals and invisible characters around the parts of the line.
      check("glyph tag, rank and arrow", AutoReply.classify("\uE001 MSG] \uE123 Calebowns \uE200 You » yo", null, false, me), pm("Calebowns"));
      check("glyphs stuck to the name", AutoReply.classify("\uE001\uE002Calebowns\uE200You» yo", null, false, me), pm("Calebowns"));
      check("small capitals tag", AutoReply.classify("ᴍꜱɢ] ꜱᴀᴋᴜʀᴀ Calebowns → You » yo", null, false, me), pm("Calebowns"));
      check("zero-width characters", AutoReply.classify("[MSG] SAKURA Cale\u200Bbowns → You » yo".replace("\u200B", ""), null, false, me), pm("Calebowns"));
      check("other arrow", AutoReply.classify("[MSG] Calebowns ➡ You » yo", null, false, me), pm("Calebowns"));
      check("sent as a player's chat message", AutoReply.classify("[MSG] SAKURA Calebowns → You » yo", "Calebowns", false, me), pm("Calebowns"));
      check("public chat starting with 'you' is no private message", AutoReply.classify("Bob123 » you there?", null, false, me), null);
      check("an arrow inside someone's public message is not", AutoReply.classify("[VIP] Bob123: Amy -> you: hi", null, false, me), null);
      check("my own message out, glyphs", AutoReply.classify("\uE001 MSG] You \uE200 Calebowns » hi", null, false, me), null);
      check("looks private: [MSG] line", AutoReply.looksPrivate("[MSG] SAKURA Calebowns → You » yo"), true);
      check("signed whisper from the game", AutoReply.classify("hello", "Bob123", true, me), pm("Bob123"));

      // Never answered.
      check("my own outgoing message", AutoReply.classify("[me -> Bob123] hi", null, false, me), null);
      check("You -> Name (outgoing)", AutoReply.classify("[You -> Bob123] hi", null, false, me), null);
      check("a private message from myself", AutoReply.classify("[Sunny_72 -> me] test", null, false, me), null);
      check("someone else's auto-reply", AutoReply.classify("[Bob123 -> me] Dude, I'm just fishing. Can you not disturb me?", null, false, me), null);
      check("a server broadcast", AutoReply.classify("The ship leaves in 5 minutes.", null, false, me), null);
      check("a broadcast with my name", AutoReply.classify("Sunny_72 caught a legendary fish!", null, false, me), null);
      check("[Server] line", AutoReply.classify("[Server] Restart in 5 minutes, Sunny_72", null, false, me), null);
      check("public chat without my name", AutoReply.classify("[VIP] Bob123: anyone selling rods?", null, false, me), null);
      check("name inside another word", AutoReply.classify("Bob123: Sunny_72x is cool", null, false, me), null);
      check("no name known", AutoReply.classify("[Bob123 -> me] hi", null, false, ""), null);

      // Public lines that say my name.
      check("server-formatted public chat", AutoReply.classify("[VIP] Bob123: hey Sunny_72 wanna trade?", null, false, me), mention("Bob123"));
      check("any letter case", AutoReply.classify("Bob123 » SUNNY_72!!", null, false, me), mention("Bob123"));
      check("signed public chat", AutoReply.classify("<Bob123> sunny_72 you afk?", "Bob123", false, me), mention("Bob123"));
      check("signed public chat from myself", AutoReply.classify("<Sunny_72> Sunny_72 here", "Sunny_72", false, me), null);
      check("signed public chat without my name", AutoReply.classify("<Bob123> hi all", "Bob123", false, me), null);

      // Replies and limits.
      AutoReply r = new AutoReply();
      String first = r.reply(pm("Bob123"), 1_000_000L, 0.0);
      check("private: answered with /r", first, "r " + AutoReply.MESSAGES.get(0));
      check("same sender within a minute: no reply", r.reply(pm("Bob123"), 1_000_000L + 30_000L, 0.5), null);
      check("another sender within 5 s: wait", r.reply(mention("Amy"), 1_000_000L + 2_000L, 0.5), null);
      String second = r.reply(mention("Amy"), 1_000_000L + 6_000L, 0.0);
      check("mention: answered with /msg to the sender, not the same message twice",
         second, "msg Amy " + AutoReply.MESSAGES.get(1));
      check("same sender after a minute: answered again", r.reply(pm("bob123"), 1_000_000L + 61_000L, 0.3) != null, true);

      AutoReply busy = new AutoReply();
      int sent = 0;
      // Twelve people, five seconds apart: all inside one minute.
      for (int i = 0; i < 12; i++) {
         if (busy.reply(pm("P" + i + "xx"), 5_000_000L + i * 5_000L, i / 12.0) != null) {
            sent++;
         }
      }
      check("at most six replies a minute", sent, 6);
      check("null in, null out", busy.reply(null, 9_000_000L, 0.1), null);

      Set<String> seen = new HashSet<>();
      AutoReply variety = new AutoReply();
      String last = null;
      boolean repeated = false;
      for (int i = 0; i < 40; i++) {
         String c = variety.reply(pm("Q" + i + "zz"), 20_000_000L + i * 61_000L, (i * 7 % 10) / 10.0);
         if (c != null) {
            seen.add(c);
            repeated |= c.equals(last);
            last = c;
         }
      }
      check("many different messages are used", seen.size() >= 8, true);
      check("never the same message twice in a row", repeated, false);
      for (String m : AutoReply.MESSAGES) {
         check("fits in chat: " + m, ("r " + m).length() <= 256, true);
      }

      System.out.println(failures == 0 ? "ALL PASSED (" + checks + " checks)" : failures + " FAILED of " + checks + " checks");
      if (failures != 0) {
         System.exit(1);
      }
   }
}
