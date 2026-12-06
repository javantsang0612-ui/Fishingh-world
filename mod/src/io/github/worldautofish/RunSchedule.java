package io.github.worldautofish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * When autofishing or mining stops by itself: after a set time, at a clock time, or both,
 * whichever comes first. Breaks (on by default): after two hours of fishing, a 30-minute break,
 * then fishing starts again by itself; the stop times count the whole run, breaks included. Set in the F12 screen; kept in config/world_autofish/schedule.txt. Plain
 * Java: the game asks {@link #due} once a second and stops the routine with the reason it returns.
 */
final class RunSchedule {
   /** The choices of the "Stop after" button, in minutes; 0 is off. */
   static final int[] STOP_AFTER_CHOICES = {0, 30, 60, 90, 120, 180, 240, 300, 360, 480, 600, 720};
   private static final Pattern CLOCK = Pattern.compile("^\\s*(\\d{1,2})(?:[:.h](\\d{2}))?\\s*$");

   /** Breaks: after this long fishing, stop for {@link #BREAK_MIN} and then start again by itself. */
   static final int FISH_MIN = 120;
   static final int BREAK_MIN = 30;

   private static volatile int stopAfterMin;
   private static volatile boolean breaks = true;
   /** Minute of the day, 0 to 1439; -1 is off. */
   private static volatile int stopAtMinute = -1;
   private static Path file;

   private RunSchedule() {
   }

   static int stopAfterMin() {
      return stopAfterMin;
   }

   static int stopAtMinute() {
      return stopAtMinute;
   }

   static boolean breaks() {
      return breaks;
   }

   static void toggleBreaks() {
      breaks = !breaks;
      save();
   }

   /** Whether a fishing stint that began at {@code fishingSince} (0: not fishing) has run long enough for a break. */
   static boolean breakDue(long fishingSince, long now) {
      return breakDue(breaks, fishingSince, now);
   }

   static boolean breakDue(boolean breaksOn, long fishingSince, long now) {
      return breaksOn && fishingSince > 0L && now - fishingSince >= FISH_MIN * 60_000L;
   }

   /** The next "Stop after" choice, round to off. */
   static void cycleStopAfter() {
      int next = STOP_AFTER_CHOICES[0];
      for (int i = 0; i < STOP_AFTER_CHOICES.length; i++) {
         if (STOP_AFTER_CHOICES[i] == stopAfterMin) {
            next = STOP_AFTER_CHOICES[(i + 1) % STOP_AFTER_CHOICES.length];
         }
      }
      stopAfterMin = next;
      save();
   }

   /** Sets "Stop at" from text such as 23:00, 7:30, 23 or 23.15; empty turns it off. Returns a problem or null. */
   static String setStopAt(String text) {
      if (text == null || text.isBlank()) {
         stopAtMinute = -1;
         save();
         return null;
      }
      int minute = parseClock(text);
      if (minute < 0) {
         return "Type a time like 23:00, or leave it empty for no stop time.";
      }
      stopAtMinute = minute;
      save();
      return null;
   }

   /** Minute of the day for "23:00", "7:30", "23", or -1. */
   static int parseClock(String text) {
      Matcher m = CLOCK.matcher(text);
      if (!m.matches()) {
         return -1;
      }
      int h = Integer.parseInt(m.group(1));
      int min = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
      return h > 23 || min > 59 ? -1 : h * 60 + min;
   }

   static String clock(int minute) {
      return minute < 0 ? "" : String.format("%02d:%02d", minute / 60, minute % 60);
   }

   static String duration(int minutes) {
      if (minutes <= 0) {
         return "off";
      }
      int h = minutes / 60;
      int m = minutes % 60;
      return h == 0 ? m + " min" : m == 0 ? h + " h" : h + " h " + m + " min";
   }

   /**
    * Why the run should stop now, or null. {@code startedAt}/{@code now} are epoch milliseconds;
    * {@code startMinute}/{@code nowMinute} are the local minutes of the day at those times.
    */
   static String due(long startedAt, int startMinute, long now, int nowMinute) {
      return due(stopAfterMin, stopAtMinute, startedAt, startMinute, now, nowMinute);
   }

   static String due(int afterMin, int atMinute, long startedAt, int startMinute, long now, int nowMinute) {
      long ranMin = Math.max(0L, (now - startedAt) / 60_000L);
      if (afterMin > 0 && ranMin >= afterMin) {
         return "Stopped by the schedule after " + duration(afterMin) + ".";
      }
      if (atMinute >= 0) {
         // Minutes from the start until the clock first shows the stop time (a start at 23:30 with a
         // stop at 01:00 stops 90 minutes later; a start right at the stop time runs a full day).
         int until = Math.floorMod(atMinute - startMinute, 1440);
         if (until == 0) {
            until = 1440;
         }
         if (ranMin >= until || ranMin >= until - 1 && nowMinute == atMinute) {
            return "Stopped by the schedule at " + clock(atMinute) + ".";
         }
      }
      return null;
   }

   /** One line for the start message, or null when nothing is set. */
   static String summary() {
      String after = stopAfterMin > 0 ? "after " + duration(stopAfterMin) : null;
      String at = stopAtMinute >= 0 ? "at " + clock(stopAtMinute) : null;
      String pause = breaks ? "Breaks: " + duration(BREAK_MIN) + " after every " + duration(FISH_MIN) + " of fishing, then it starts again by itself." : null;
      if (after == null && at == null) {
         return pause;
      }
      return (pause == null ? "" : pause + " ") + "Schedule: stops " + (after != null && at != null ? after + " or " + at + ", whichever comes first" : after != null ? after : at) + ".";
   }

   static void load(Path configDir) {
      file = configDir.resolve("world_autofish").resolve("schedule.txt");
      try {
         if (Files.isRegularFile(file)) {
            String[] parts = Files.readString(file, StandardCharsets.UTF_8).strip().split("\\s+");
            int after = Integer.parseInt(parts[0]);
            int at = parts.length > 1 ? Integer.parseInt(parts[1]) : -1;
            stopAfterMin = after >= 0 && after <= 24 * 60 ? after : 0;
            stopAtMinute = at >= -1 && at < 1440 ? at : -1;
            breaks = parts.length <= 2 || !parts[2].equals("0");
         }
      } catch (IOException | RuntimeException e) {
         stopAfterMin = 0;
         stopAtMinute = -1;
         breaks = true;
      }
   }

   private static void save() {
      Path f = file;
      if (f == null) {
         return;
      }
      try {
         Files.createDirectories(f.getParent());
         Files.writeString(f, stopAfterMin + " " + stopAtMinute + " " + (breaks ? 1 : 0), StandardCharsets.UTF_8);
      } catch (IOException | RuntimeException e) {
         // Kept for this run only.
      }
   }
}
