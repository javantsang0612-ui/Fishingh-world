package io.github.worldautofish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.GraphicsPreset;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.server.level.ParticleStatus;

/**
 * Power saver: while the routine runs (fishing, mining, a break, or a retry), Minecraft is put on
 * its lowest video settings and 10 frames a second, so the laptop's graphics card and processor do
 * as little as possible. The routine itself is not slowed: it runs on game ticks (20 a second),
 * which do not depend on the frame rate. When the routine stops, or the power saver is switched off
 * (F12), the player's own settings come back exactly as they were.
 *
 * <p>The player's settings are also written to config/world_autofish/powersaver-restore.txt while
 * the low ones are in use, so that a crash cannot leave the game stuck on them: they are put back
 * at the next start. The on/off choice is kept in config/world_autofish/powersaver.txt (on by default).
 */
final class PowerSaver {
   /** The lowest frame rate Minecraft's own setting allows. */
   static final int FPS = 10;
   /** At most this render distance (chunks): far enough to see Captain Pinkfin and the shore, little to draw. */
   static final int MAX_RENDER_DISTANCE = 6;

   private static volatile boolean enabled = true;
   private static Path file;
   private static Path restoreFile;
   private static boolean applied;
   private static boolean recovered;

   /** One setting: how to read it, what the low value is, and how to read it back from the restore file. */
   private static final class Entry<T> {
      final String key;
      final Function<Options, OptionInstance<T>> option;
      final UnaryOperator<T> low;
      final Function<String, T> parse;
      T saved;

      Entry(String key, Function<Options, OptionInstance<T>> option, UnaryOperator<T> low, Function<String, T> parse) {
         this.key = key;
         this.option = option;
         this.low = low;
         this.parse = parse;
      }

      void apply(Options options) {
         OptionInstance<T> instance = this.option.apply(options);
         this.saved = instance.get();
         set(instance, this.low.apply(this.saved));
      }

      void restore(Options options) {
         if (this.saved != null) {
            set(this.option.apply(options), this.saved);
            this.saved = null;
         }
      }

      void restoreFrom(Options options, String text) {
         try {
            set(this.option.apply(options), this.parse.apply(text));
         } catch (RuntimeException e) {
            // An old or damaged line: leave that setting as it is.
         }
      }

      String savedText() {
         return this.saved instanceof Enum<?> e ? e.name() : String.valueOf(this.saved);
      }

      private static <T> void set(OptionInstance<T> instance, T value) {
         if (value == null || Objects.equals(instance.get(), value)) {
            return;
         }
         try {
            if (instance.values().validateValue(value).isPresent()) {
               instance.set(value);
            }
         } catch (RuntimeException e) {
            // A setting this version does not take: skip it.
         }
      }
   }

   /** The graphics preset goes back first, then every setting on its own (the preset may change them). */
   private static final List<Entry<?>> ENTRIES = List.of(
      new Entry<>("graphicsPreset", Options::graphicsPreset, v -> v, s -> GraphicsPreset.valueOf(s)),
      new Entry<>("framerateLimit", Options::framerateLimit, v -> FPS, Integer::valueOf),
      new Entry<>("enableVsync", Options::enableVsync, v -> false, Boolean::valueOf),
      new Entry<>("inactivityFpsLimit", Options::inactivityFpsLimit, v -> InactivityFpsLimit.AFK, s -> InactivityFpsLimit.valueOf(s)),
      new Entry<>("renderDistance", Options::renderDistance, v -> Math.min(v, MAX_RENDER_DISTANCE), Integer::valueOf),
      new Entry<>("entityDistanceScaling", Options::entityDistanceScaling, v -> 0.5, Double::valueOf),
      new Entry<>("cloudStatus", Options::cloudStatus, v -> CloudStatus.OFF, s -> CloudStatus.valueOf(s)),
      new Entry<>("particles", Options::particles, v -> ParticleStatus.MINIMAL, s -> ParticleStatus.valueOf(s)),
      new Entry<>("entityShadows", Options::entityShadows, v -> false, Boolean::valueOf),
      new Entry<>("ambientOcclusion", Options::ambientOcclusion, v -> false, Boolean::valueOf),
      new Entry<>("biomeBlendRadius", Options::biomeBlendRadius, v -> 0, Integer::valueOf),
      new Entry<>("improvedTransparency", Options::improvedTransparency, v -> false, Boolean::valueOf),
      new Entry<>("chunkSectionFadeInTime", Options::chunkSectionFadeInTime, v -> 0.0, Double::valueOf),
      new Entry<>("bobView", Options::bobView, v -> false, Boolean::valueOf)
   );

   private PowerSaver() {
   }

   static boolean enabled() {
      return enabled;
   }

   static void load(Path configDir) {
      Path dir = configDir.resolve("world_autofish");
      file = dir.resolve("powersaver.txt");
      restoreFile = dir.resolve("powersaver-restore.txt");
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

   /**
    * Every tick: low settings while {@code routineRunning} (and the power saver is on), the
    * player's own settings otherwise. {@code say} puts a line in chat.
    */
   static void tick(Minecraft mc, boolean routineRunning, Consumer<String> say) {
      if (mc.options == null) {
         return;
      }
      if (!recovered) {
         recovered = true;
         recoverAfterCrash(mc.options);
      }
      boolean want = enabled && routineRunning && mc.player != null && mc.level != null;
      if (want && !applied) {
         apply(mc.options);
         say.accept("Power saver on: lowest settings and " + FPS + " FPS while the routine runs. Your settings come back when it stops (switch it off in F12).");
      } else if (!want && applied) {
         restore(mc.options);
         say.accept("Power saver off: your own video settings are back.");
      }
   }

   /** Minecraft is closing: put the player's settings back and save them. */
   static void shutdown(Minecraft mc) {
      if (applied && mc.options != null) {
         restore(mc.options);
      }
   }

   private static void apply(Options options) {
      Map<String, String> before = new LinkedHashMap<>();
      for (Entry<?> entry : ENTRIES) {
         entry.apply(options);
         before.put(entry.key, entry.savedText());
      }
      applied = true;
      writeRestoreFile(before);
   }

   private static void restore(Options options) {
      for (Entry<?> entry : ENTRIES) {
         entry.restore(options);
      }
      applied = false;
      save(options);
      deleteRestoreFile();
   }

   /** Settings left from a run that crashed with the low ones on: put them back. */
   private static void recoverAfterCrash(Options options) {
      Path f = restoreFile;
      if (f == null || !Files.isRegularFile(f)) {
         return;
      }
      try {
         Map<String, String> before = new LinkedHashMap<>();
         for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            int eq = line.indexOf('=');
            if (eq > 0) {
               before.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
            }
         }
         for (Entry<?> entry : ENTRIES) {
            String text = before.get(entry.key);
            if (text != null) {
               entry.restoreFrom(options, text);
            }
         }
         save(options);
      } catch (IOException | RuntimeException e) {
         // Could not read it: the settings stay as they are.
      }
      deleteRestoreFile();
   }

   private static void save(Options options) {
      try {
         options.save();
      } catch (RuntimeException e) {
         // Saved next time the game saves its options.
      }
   }

   private static void writeRestoreFile(Map<String, String> before) {
      Path f = restoreFile;
      if (f == null) {
         return;
      }
      List<String> lines = new ArrayList<>();
      before.forEach((k, v) -> lines.add(k + "=" + v));
      try {
         Files.createDirectories(f.getParent());
         Files.write(f, lines, StandardCharsets.UTF_8);
      } catch (IOException | RuntimeException e) {
         // Only a safety net.
      }
   }

   private static void deleteRestoreFile() {
      Path f = restoreFile;
      if (f == null) {
         return;
      }
      try {
         Files.deleteIfExists(f);
      } catch (IOException | RuntimeException e) {
         // Left for the next start, which puts the same settings back.
      }
   }
}
