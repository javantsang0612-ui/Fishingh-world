package io.github.worldautofish;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.world.BossEvent;

/** The texts of the boss bars shown at the top of the screen, kept up to date by a mixin. */
public final class BossBars {
   private static final Pattern CHAINS = Pattern.compile("chains:?(\\d+)/(\\d+)");
   private static final Pattern SECONDS = Pattern.compile("\\|?(\\d+)s$");
   /** A title, subtitle or action bar text counts as on screen this long after it came (ns). */
   private static final long SCREEN_TEXT_NANOS = 3_000_000_000L;
   private static volatile List<String> texts = List.of();
   // Titles, subtitles and action bars each keep their own text, so one cannot hide another.
   private static volatile String title = "";
   private static volatile long titleAt = System.nanoTime() - SCREEN_TEXT_NANOS;
   private static volatile String subtitle = "";
   private static volatile long subtitleAt = System.nanoTime() - SCREEN_TEXT_NANOS;
   private static volatile String actionBar = "";
   private static volatile long actionBarAt = System.nanoTime() - SCREEN_TEXT_NANOS;

   private BossBars() {
   }

   public static void update(Collection<? extends BossEvent> events) {
      List<String> copy = new ArrayList<>();
      for (BossEvent event : events) {
         copy.add(event.getName().getString());
      }
      texts = List.copyOf(copy);
   }

   /** A title the server just showed. */
   public static void title(net.minecraft.network.chat.Component text) {
      if (text != null) {
         title = text.getString();
         titleAt = System.nanoTime();
      }
   }

   /** A subtitle the server just showed. */
   public static void subtitle(net.minecraft.network.chat.Component text) {
      if (text != null) {
         subtitle = text.getString();
         subtitleAt = System.nanoTime();
      }
   }

   /** An action bar text the server just showed (its own packet, or a chat overlay). */
   public static void actionBar(net.minecraft.network.chat.Component text) {
      if (text != null) {
         actionBar = text.getString();
         actionBarAt = System.nanoTime();
      }
   }

   static List<String> texts() {
      List<String> all = new ArrayList<>(texts);
      long now = System.nanoTime();
      if (now - titleAt < SCREEN_TEXT_NANOS) {
         all.add(title);
      }
      if (now - subtitleAt < SCREEN_TEXT_NANOS) {
         all.add(subtitle);
      }
      if (now - actionBarAt < SCREEN_TEXT_NANOS) {
         all.add(actionBar);
      }
      return all;
   }

   /** The chain counter of a crate event, such as {6, 6} for "Chains: 6/6 | 21s", or null. */
   static int[] chains() {
      for (String text : texts()) {
         int[] found = chains(text);
         if (found != null) {
            return found;
         }
      }
      return null;
   }

   static int[] chains(String text) {
      String compact = FishingMathGame.clean(text).toLowerCase().replaceAll("[^a-z0-9:/|]", "");
      Matcher matcher = CHAINS.matcher(compact);
      if (!matcher.find()) {
         return null;
      }
      int seconds = -1;
      Matcher time = SECONDS.matcher(compact);
      if (time.find()) {
         seconds = Integer.parseInt(time.group(1));
      }
      return new int[]{Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)), seconds};
   }
}
