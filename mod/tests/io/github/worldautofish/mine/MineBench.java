package io.github.worldautofish.mine;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/**
 * Runs miners through the scenarios and prints a table.
 *
 * <pre>
 *   java -cp tests:classes:deps io.github.worldautofish.mine.MineBench [options]
 *     --miner baseline|current|both   (default both)
 *     --scenario NAME[,NAME...]       (default all: exposed buried nocoal blocked reset-walk reset-mine mixed)
 *     --repeats N                     timed repeats per run after the warm-up (default 3)
 *     --ticks N                       override every scenario's length
 *     --pick iron|diamond-eff5|instant the pickaxe (default iron: unenchanted iron)
 *     --log                           print each run's decisions (targets, skips, server events)
 * </pre>
 *
 * <p>Behaviour metrics are deterministic (every repeat gives the same trace; the bench checks).
 * Times are the miner's own tick (System.nanoTime around Miner.tick, which includes the planner,
 * the raycasts and the route searches, but not the simulated physics), after a JIT warm-up run
 * of every scenario; mean, p95 and max per tick are the median over the repeats.
 */
public final class MineBench {
   /** The real console: the game's bootstrap sends System.out through its logger. */
   static final PrintStream OUT = System.out;

   static {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
   }

   /** Per-tick miner time over a run, in nanoseconds. */
   public record Timing(double mean, long p95, long max, int slowTicks) {
   }

   /** One miner in one scenario: the behaviour of the first run and the median timing of the repeats. */
   public record Result(MineSim.Metrics metrics, Timing timing, boolean deterministic) {
   }

   /** A miner tick slower than this is counted as a spike (a client tick has 50 ms for everything). */
   public static final long SLOW_TICK_NANOS = 2_000_000L;

   private MineBench() {
   }

   /** Runs once with the iron pickaxe, untimed use (checks). */
   public static MineSim.Metrics once(Supplier<Miner> miner, Scenario scenario) {
      return once(miner, scenario, MineSim.Pickaxe.iron());
   }

   public static MineSim.Metrics once(Supplier<Miner> miner, Scenario scenario, MineSim.Pickaxe pickaxe) {
      return new MineSim(scenario, miner.get(), pickaxe).run();
   }

   /** Runs {@code repeats} times with the iron pickaxe and takes the median timing. */
   public static Result measure(Supplier<Miner> miner, Scenario scenario, int repeats) {
      return measure(miner, scenario, repeats, MineSim.Pickaxe.iron());
   }

   public static Result measure(Supplier<Miner> miner, Scenario scenario, int repeats, MineSim.Pickaxe pickaxe) {
      List<MineSim.Metrics> runs = new ArrayList<>();
      for (int i = 0; i < Math.max(1, repeats); i++) {
         runs.add(once(miner, scenario, pickaxe));
      }
      MineSim.Metrics first = runs.getFirst();
      boolean same = runs.stream().allMatch(m -> m.trace() == first.trace());
      double[] means = runs.stream().mapToDouble(MineSim.Metrics::nanosMean).sorted().toArray();
      long[] p95s = runs.stream().mapToLong(m -> m.nanosPercentile(95.0)).sorted().toArray();
      long[] maxes = runs.stream().mapToLong(MineSim.Metrics::nanosMax).sorted().toArray();
      int[] slow = runs.stream().mapToInt(m -> m.ticksOver(SLOW_TICK_NANOS)).sorted().toArray();
      return new Result(first, new Timing(means[means.length / 2], p95s[p95s.length / 2], maxes[maxes.length / 2], slow[slow.length / 2]), same);
   }

   public static void main(String[] args) {
      String which = "both";
      List<Scenario> scenarios = MineScenarios.all();
      int repeats = 3;
      int ticks = -1;
      boolean log = false;
      MineSim.Pickaxe pickaxe = MineSim.Pickaxe.iron();
      for (int i = 0; i < args.length; i++) {
         switch (args[i]) {
            case "--pick" -> pickaxe = MineSim.Pickaxe.byName(args[++i]);
            case "--miner" -> which = args[++i];
            case "--scenario" -> scenarios = Arrays.stream(args[++i].split(",")).map(MineScenarios::byName).toList();
            case "--repeats" -> repeats = Integer.parseInt(args[++i]);
            case "--ticks" -> ticks = Integer.parseInt(args[++i]);
            case "--log" -> log = true;
            default -> throw new IllegalArgumentException("Unknown option " + args[i]);
         }
      }
      if (ticks > 0) {
         int t = ticks;
         scenarios = scenarios.stream().map(s -> s.withTicks(t)).toList();
      }
      List<Supplier<Miner>> miners = switch (which) {
         case "baseline" -> List.of(Miner.BASELINE);
         case "current" -> List.of(Miner.CURRENT);
         default -> List.of(Miner.BASELINE, Miner.CURRENT);
      };

      long warmStart = System.nanoTime();
      for (Scenario scenario : scenarios) {
         for (Supplier<Miner> miner : miners) {
            once(miner, scenario, pickaxe);
         }
      }
      OUT.printf(Locale.ROOT, "Pickaxe: %s. Warm-up %.1f s. Timings: median of %d runs.%n",
         pickaxe.name(), (System.nanoTime() - warmStart) / 1.0E9, repeats);
      OUT.println(LEGEND);
      OUT.println(header());
      List<Result> baseline = new ArrayList<>();
      for (Scenario scenario : scenarios) {
         Result base = null;
         for (Supplier<Miner> miner : miners) {
            Result result = measure(miner, scenario, repeats, pickaxe);
            OUT.println(row(result));
            if (log) {
               result.metrics().log().forEach(line -> OUT.println("      " + line));
            }
            if (base == null) {
               base = result;
               baseline.add(result);
            } else {
               OUT.println("      same run as " + base.metrics().miner + ": "
                  + (base.metrics().trace() == result.metrics().trace() ? "yes, tick for tick" : "no"));
            }
         }
      }
   }

   public static String header() {
      return String.format(Locale.ROOT, "%-11s %-24s %7s %5s %6s %6s %6s %6s %7s %10s %5s %5s %5s %6s %7s %6s %6s %5s %7s %8s %7s %8s %6s %7s %10s %9s %9s %5s %s",
         "scenario", "miner", "coal/m", "coal", "filler", "fill/m", "idle%", "idleT%", "1stcoal", "stuck ep/t", "skips", "repl", "noTg", "routes",
         "resume", "rev/m", "stop/p", "over", "pause/b", "reads/t", "rays/t", "ground/t", "dig/t", "work^", "ns/t mean", "p95", "max", ">2ms", "trace");
   }

   public static String row(Result result) {
      MineSim.Metrics m = result.metrics();
      String resume = m.resumeToTarget.isEmpty() ? "-" : m.resumeToTarget.getFirst() + "/" + m.resumeToBreak.getFirst();
      return String.format(Locale.ROOT, "%-11s %-24s %7.1f %5d %6d %6.1f %6.1f %6.1f %7s %4d/%-5d %5d %5d %5d %6d %7s %6.1f %6.2f %5.2f %7.2f %8.0f %7.1f %8.0f %6.0f %7d %10.0f %9d %9d %5d %016x%s%s",
         m.scenario, m.miner, m.coalPerMinute(), m.coal, m.filler, m.fillerPerMinute(), m.idlePercent(), 100.0 * m.idleWithTarget / m.ticks,
         Double.isNaN(m.firstCoalSeconds()) ? "-" : String.format(Locale.ROOT, "%.1fs", m.firstCoalSeconds()),
         m.stuckEpisodes, m.stuckTicks, m.skipCount(), m.replans, m.noTargetSearches, m.routeSearches + m.digSearches, resume,
         m.yawReversalsPerWalkMinute(), m.stopsPerPath(), m.overshootMean(), m.pausesAfterBreaks(),
         (double)m.blockReads / m.ticks, (double)m.raycasts / m.ticks, (double)(m.surfaceCalls + m.clearCalls) / m.ticks, (double)m.digSpots / m.ticks, m.workMax,
         result.timing().mean(), result.timing().p95(), result.timing().max(), result.timing().slowTicks(), m.trace(),
         result.deterministic() ? "" : " NOT DETERMINISTIC",
         m.stopped ? " STOPPED: " + m.stopReason : "");
   }

   /** What the columns mean. */
   public static final String LEGEND = """
      coal/m   coal ore broken per simulated minute      coal, filler, fill/m  blocks broken (filler = stone + cobblestone), filler per minute
      idle%    ticks with neither movement (>= 0.02 blocks horizontally; jumping in place does not count) nor break progress
      idleT%   idle ticks with a target (aiming, waiting out the destroy delay, stuck); the rest had no target
      1stcoal  time to the first coal broken
      stuck    episodes / ticks stuck: walk keys held but under 0.5 blocks covered and nothing broken in 2 s; ends on 1 block moved or progress
      skips    targets given up                             repl  walks re-planned after stalling
      noTg     searches that found nothing                  routes  route searches (walking routes and the current miner's dig routes)
      resume   ticks from a mine reset to the next target / to the next block broken
      rev/m    yaw turns reversing direction per minute of walking; stop/p  stops part way per route walked; over  mean blocks past a route's end
      pause/b  ticks standing around after each block broken (on the ground, not moving, no break progress, not counting the destroy delay down)
      reads/t  block reads per tick (scans and raycasts); rays/t raycasts per tick; ground/t route-search ground checks per tick; dig/t dig-route spots searched per tick
      work^    the most route-search and sight work in one tick (ground checks + dig-route spots + raycasts; deterministic)
      ns/t     miner time per tick (planner, raycasts, routes, steering): mean, p95, max; >2ms ticks over 2 ms; median of the repeats
               (wall clock: depends on the machine and on noise; the game's own ground checks cost more than the simulator's)
      trace    hash of the run: equal hashes, identical runs tick for tick""";
}
