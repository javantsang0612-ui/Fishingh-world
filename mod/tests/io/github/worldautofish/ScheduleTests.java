package io.github.worldautofish;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Offline checks for the stop schedule. No game classes. */
public final class ScheduleTests {
   private static int checks;
   private static int failures;

   private static void check(String name, Object actual, Object expected) {
      checks++;
      if (!Objects.equals(actual, expected)) {
         failures++;
         System.out.println("FAIL " + name + " -> " + actual + " (wanted " + expected + ")");
      }
   }

   private static final long MIN = 60_000L;

   public static void main(String[] args) throws Exception {
      check("23:00", RunSchedule.parseClock("23:00"), 23 * 60);
      check("7:30", RunSchedule.parseClock("7:30"), 7 * 60 + 30);
      check("23", RunSchedule.parseClock("23"), 23 * 60);
      check("23.15", RunSchedule.parseClock("23.15"), 23 * 60 + 15);
      check("0:05", RunSchedule.parseClock("0:05"), 5);
      check("24:00 is not a time", RunSchedule.parseClock("24:00"), -1);
      check("12:60 is not a time", RunSchedule.parseClock("12:60"), -1);
      check("words are not a time", RunSchedule.parseClock("soon"), -1);
      check("clock text", RunSchedule.clock(7 * 60 + 5), "07:05");
      check("duration 90", RunSchedule.duration(90), "1 h 30 min");
      check("duration 120", RunSchedule.duration(120), "2 h");
      check("duration 30", RunSchedule.duration(30), "30 min");

      long start = 1_000_000_000_000L;
      int startMin = 20 * 60; // 20:00
      check("nothing set: never stops", RunSchedule.due(0, -1, start, startMin, start + 900 * MIN, 11 * 60), null);
      check("stop after 2 h: not yet at 1 h 59", RunSchedule.due(120, -1, start, startMin, start + 119 * MIN, startMin + 119), null);
      check("stop after 2 h: at 2 h", RunSchedule.due(120, -1, start, startMin, start + 120 * MIN, startMin + 120),
         "Stopped by the schedule after 2 h.");
      check("stop at 23:00: not at 22:59", RunSchedule.due(0, 23 * 60, start, startMin, start + 179 * MIN, 22 * 60 + 59), null);
      check("stop at 23:00: at 23:00", RunSchedule.due(0, 23 * 60, start, startMin, start + 180 * MIN, 23 * 60),
         "Stopped by the schedule at 23:00.");
      check("stop at 01:00 from 23:30 crosses midnight: not at 00:59",
         RunSchedule.due(0, 60, start, 23 * 60 + 30, start + 89 * MIN, 59), null);
      check("stop at 01:00 from 23:30: at 01:00", RunSchedule.due(0, 60, start, 23 * 60 + 30, start + 90 * MIN, 60),
         "Stopped by the schedule at 01:00.");
      check("started a few seconds before the stop time: stops on the minute",
         RunSchedule.due(0, 23 * 60, start, 22 * 60 + 59, start + 10_000L, 23 * 60), "Stopped by the schedule at 23:00.");
      check("started right at the stop time: runs until it comes round again",
         RunSchedule.due(0, 23 * 60, start, 23 * 60, start + 60 * MIN, 0), null);
      check("both set: the earlier wins (after)", RunSchedule.due(60, 23 * 60, start, startMin, start + 60 * MIN, 21 * 60),
         "Stopped by the schedule after 1 h.");
      check("both set: the earlier wins (at)", RunSchedule.due(600, 21 * 60, start, startMin, start + 60 * MIN, 21 * 60),
         "Stopped by the schedule at 21:00.");

      check("break: not before 2 h of fishing", RunSchedule.breakDue(true, start, start + 119 * MIN), false);
      check("break: at 2 h of fishing", RunSchedule.breakDue(true, start, start + 120 * MIN), true);
      check("break: not when breaks are off", RunSchedule.breakDue(false, start, start + 300 * MIN), false);
      check("break: not when not fishing", RunSchedule.breakDue(true, 0L, start), false);

      Path dir = Files.createTempDirectory("schedule-test");
      RunSchedule.load(dir);
      check("defaults: breaks on", RunSchedule.breaks(), true);
      check("defaults: only the breaks", RunSchedule.summary(),
         "Breaks: 30 min after every 2 h of fishing, then it starts again by itself.");
      RunSchedule.toggleBreaks();
      check("breaks off", RunSchedule.breaks(), false);
      check("defaults with breaks off: nothing", RunSchedule.summary(), null);
      RunSchedule.cycleStopAfter();
      check("first choice: 30 min", RunSchedule.stopAfterMin(), 30);
      for (int i = 0; i < RunSchedule.STOP_AFTER_CHOICES.length - 1; i++) {
         RunSchedule.cycleStopAfter();
      }
      check("cycles round to off", RunSchedule.stopAfterMin(), 0);
      RunSchedule.cycleStopAfter();
      RunSchedule.cycleStopAfter();
      check("a bad time is refused", RunSchedule.setStopAt("25:00") != null, true);
      check("a good time is taken", RunSchedule.setStopAt("23:30"), null);
      check("summary", RunSchedule.summary(), "Schedule: stops after 1 h or at 23:30, whichever comes first.");
      RunSchedule.load(dir);
      check("kept across restarts: after", RunSchedule.stopAfterMin(), 60);
      check("kept across restarts: at", RunSchedule.stopAtMinute(), 23 * 60 + 30);
      check("kept across restarts: breaks off", RunSchedule.breaks(), false);
      RunSchedule.toggleBreaks();
      check("summary with breaks and a stop", RunSchedule.summary(),
         "Breaks: 30 min after every 2 h of fishing, then it starts again by itself. Schedule: stops after 1 h or at 23:30, whichever comes first.");
      RunSchedule.toggleBreaks();
      Files.writeString(dir.resolve("world_autofish").resolve("schedule.txt"), "60 -1");
      RunSchedule.load(dir);
      check("a 1.15.2 file: breaks on", RunSchedule.breaks(), true);
      RunSchedule.toggleBreaks();
      check("empty turns the time off", RunSchedule.setStopAt(" "), null);
      check("summary with only a duration", RunSchedule.summary(), "Schedule: stops after 1 h.");
      Files.writeString(dir.resolve("world_autofish").resolve("schedule.txt"), "garbage");
      RunSchedule.load(dir);
      check("a broken file means no stop times", RunSchedule.stopAfterMin() == 0 && RunSchedule.stopAtMinute() == -1, true);
      check("a broken file: breaks on", RunSchedule.breaks(), true);

      System.out.println(failures == 0 ? "ALL PASSED (" + checks + " checks)" : failures + " FAILED of " + checks + " checks");
      if (failures != 0) {
         System.exit(1);
      }
   }
}
