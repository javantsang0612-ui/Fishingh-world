package io.github.worldautofish.mine;

import io.github.worldautofish.CoalMiner;
import io.github.worldautofish.MineActions;
import io.github.worldautofish.MineBody;
import io.github.worldautofish.MineEvents;
import io.github.worldautofish.MineWorld;
import io.github.worldautofish.WalkPath;
import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * Checks of the mine simulator and of the F7 miner's behaviour in it, run by build.sh. Every
 * check holds for the 1.14.3 baseline, so the build is green before the miner is improved; the
 * behaviour checks run for both the baseline and the mod's current miner.
 *
 * <p>{@link #improvementTargets} then requires the mod's miner to beat the baseline: a clear margin
 * in the mixed mine, no regression in any scenario, quick recovery from a cut route and from both
 * resets, smoother walking, and less planner work and time.
 */
public final class MineTests {
   /** The real console: the game's bootstrap sends System.out through its logger. */
   static final PrintStream OUT = System.out;
   static int fails;
   static int checks;

   static {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
   }

   private MineTests() {
   }

   static void check(String what, boolean ok, Object detail) {
      checks++;
      if (!ok) {
         fails++;
      }
      OUT.println((ok ? "PASS " : "FAIL ") + what + " -> " + detail);
   }

   /** For phase 2: the current miner must reach {@code factor} times the baseline's value (higher is better). */
   static void beats(String what, double current, double baseline, double factor) {
      check(what + " (current " + fmt(current) + " vs baseline " + fmt(baseline) + ", needs x" + factor + ")", current >= baseline * factor, fmt(current / Math.max(1e-9, baseline)));
   }

   /** For phase 2: the current miner must get {@code current} down to {@code factor} times the baseline's (lower is better). */
   static void below(String what, double current, double baseline, double factor) {
      check(what + " (current " + fmt(current) + " vs baseline " + fmt(baseline) + ", needs x" + factor + ")", current <= baseline * factor, fmt(current / Math.max(1e-9, baseline)));
   }

   static String fmt(double v) {
      return String.format(Locale.ROOT, "%.2f", v);
   }

   public static void main(String[] args) {
      simulatorChecks();
      Map<String, MineSim.Metrics> base = runAll(Miner.BASELINE);
      Map<String, MineSim.Metrics> cur = runAll(Miner.CURRENT);
      behaviourChecks("baseline", base, true);
      behaviourChecks("current", cur, false);
      hazardChecks();
      rollbackChecks();
      MineSim.Metrics again = MineBench.once(Miner.BASELINE, MineScenarios.exposed());
      check("baseline runs are deterministic (same trace twice)", again.trace() == base.get("exposed").trace(), Long.toHexString(again.trace()));
      int same = 0;
      for (String name : base.keySet()) {
         if (base.get(name).trace() == cur.get(name).trace()) {
            same++;
         }
      }
      OUT.println("INFO current miner runs tick for tick like the baseline in " + same + " of " + base.size() + " scenarios");
      improvementTargets(base, cur);
      otherPickaxesAndSeeds();
      OUT.println(fails == 0 ? "ALL PASSED (" + checks + " mine checks)" : fails + " of " + checks + " mine checks FAILED");
      if (fails != 0) {
         System.exit(1);
      }
   }

   /**
    * What the upgraded miner must do better than the 1.14.3 baseline, on the same layouts with the
    * same pickaxe. Behaviour numbers are deterministic; planner time is the median of several timed
    * runs (summed over all scenarios), backed by deterministic work counters.
    */
   static void improvementTargets(Map<String, MineSim.Metrics> base, Map<String, MineSim.Metrics> cur) {
      if (base.size() != cur.size() || base.isEmpty()) {
         check("both miners ran every scenario", false, base.keySet() + " / " + cur.keySet());
         return;
      }
      // A clear margin in the mixed mine.
      MineSim.Metrics bm = base.get("mixed");
      MineSim.Metrics cm = cur.get("mixed");
      beats("mixed: coal per minute", cm.coalPerMinute(), bm.coalPerMinute(), 1.5);
      below("mixed: idle %", cm.idlePercent(), bm.idlePercent(), 0.7);

      // No regression anywhere.
      int baseFirst = 0;
      int curFirst = 0;
      for (String name : base.keySet()) {
         MineSim.Metrics b = base.get(name);
         MineSim.Metrics c = cur.get(name);
         beats(name + ": coal per minute, no regression", c.coalPerMinute(), b.coalPerMinute(), 1.0);
         below(name + ": idle %, no regression", c.idlePercent(), b.idlePercent(), 1.0);
         if (b.firstCoalTick > 0) {
            // Within a quarter second of the baseline's (it may go for a vein over a lone block first).
            check(name + ": first coal no later than the baseline's + 0.25 s", c.firstCoalTick > 0 && c.firstCoalTick <= b.firstCoalTick + 5,
               c.firstCoalSeconds() + " s vs " + b.firstCoalSeconds() + " s");
            baseFirst += b.firstCoalTick;
            curFirst += c.firstCoalTick;
         }
         check(name + ": no more time stuck than the baseline", c.stuckTicks <= b.stuckTicks, c.stuckTicks + " vs " + b.stuckTicks + " ticks");
         check(name + ": no more skips than the baseline + 2", c.skipCount() <= b.skipCount() + 2, c.skipCount() + " vs " + b.skipCount());
         below(name + ": block reads per tick", (double)c.blockReads / c.ticks, (double)b.blockReads / b.ticks, 0.5);
         below(name + ": raycasts per tick", (double)c.raycasts / c.ticks, (double)b.raycasts / b.ticks, 1.0);
      }
      below("all: time to the first coal (sum over the scenarios, ticks)", curFirst, baseFirst, 0.8);
      beats("nocoal: the stone/cobblestone fallback, filler per minute", cur.get("nocoal").fillerPerMinute(), base.get("nocoal").fillerPerMinute(), 1.2);

      // The blocked path: coal again soon after the door closed.
      MineSim.Metrics bb = base.get("blocked");
      MineSim.Metrics cb = cur.get("blocked");
      int closed = closedDoorTick(cb);
      int recovered = recovery(cb, closed);
      int baseRecovered = recovery(bb, closedDoorTick(bb));
      check("blocked: coal within 10 s of the door closing", recovered > 0 && recovered <= 200, recovered + " ticks (baseline " + baseRecovered + ")");
      check("blocked: recovers no slower than the baseline", recovered > 0 && (baseRecovered < 0 || recovered <= baseRecovered), recovered + " vs " + baseRecovered + " ticks");
      blockedThroughput();

      // Both resets: back to work quickly, and as much coal after the reset as the baseline.
      for (String name : List.of("reset-walk", "reset-mine")) {
         MineSim.Metrics b = base.get(name);
         MineSim.Metrics c = cur.get(name);
         int toBreak = c.resumeToBreak.isEmpty() ? -1 : c.resumeToBreak.getFirst();
         int baseToBreak = b.resumeToBreak.isEmpty() ? -1 : b.resumeToBreak.getFirst();
         check(name + ": first block after the reset no later than the baseline's", toBreak > 0 && toBreak <= baseToBreak, toBreak + " vs " + baseToBreak + " ticks");
         int resetTick = c.resetTicks.getFirst();
         int baseReset = b.resetTicks.getFirst();
         long after = c.coalTicks.stream().filter(t -> t > resetTick).count();
         long baseAfter = b.coalTicks.stream().filter(t -> t > baseReset).count();
         check(name + ": coal after the reset at least the baseline's", after >= baseAfter, after + " vs " + baseAfter);
      }

      // Smooth walking: fewer turn reversals, no more stops part way, little overshoot.
      int baseWalk = 0;
      int curWalk = 0;
      int baseReversals = 0;
      int curReversals = 0;
      int basePaths = 0;
      int curPaths = 0;
      int baseExtra = 0;
      int curExtra = 0;
      double overshoot = 0.0;
      double overshootMax = 0.0;
      for (String name : base.keySet()) {
         MineSim.Metrics b = base.get(name);
         MineSim.Metrics c = cur.get(name);
         baseWalk += b.walkTicks;
         curWalk += c.walkTicks;
         baseReversals += b.yawReversals;
         curReversals += c.yawReversals;
         basePaths += b.pathsWalked;
         curPaths += c.pathsWalked;
         baseExtra += b.extraStarts;
         curExtra += c.extraStarts;
         overshoot += c.overshootSum;
         overshootMax = Math.max(overshootMax, c.overshootMax);
         if (b.walkTicks >= 200) {
            below(name + ": yaw reversals per walking minute", c.yawReversalsPerWalkMinute(), b.yawReversalsPerWalkMinute(), 1.0);
         }
      }
      below("all: yaw reversals per walking minute", curReversals / (curWalk / 1200.0), baseReversals / (baseWalk / 1200.0), 0.7);
      // A guard only: neither miner stops part way along a route (both 0), so this shows no gain.
      check("all: no more stops part way along a route than the baseline (guard)", curExtra <= baseExtra, curExtra + " vs " + baseExtra);
      // Standing around between blocks: from a block broken to the next movement or break progress.
      int basePause = 0;
      int curPause = 0;
      int baseBroken = 0;
      int curBroken = 0;
      for (String name : base.keySet()) {
         MineSim.Metrics b = base.get(name);
         MineSim.Metrics c = cur.get(name);
         basePause += b.pauseTicks;
         curPause += c.pauseTicks;
         baseBroken += b.coal + b.filler + b.otherBroken;
         curBroken += c.coal + c.filler + c.otherBroken;
         below(name + ": ticks standing around after each block broken", c.pausesAfterBreaks(), b.pausesAfterBreaks(), 1.0);
      }
      double curPauseMean = (double)curPause / Math.max(1, curBroken);
      below("all: ticks standing around after each block broken", curPauseMean, (double)basePause / Math.max(1, baseBroken), 0.5);
      check("all: under 2 ticks standing around per block broken", curPauseMean < 2.0, fmt(curPauseMean));
      check("all: mean overshoot past a route's end under 0.1 block", overshoot / curPaths < 0.1, fmt(overshoot / curPaths));
      check("all: largest overshoot past a route's end under 0.5 block", overshootMax < 0.5, fmt(overshootMax));

      // Cheaper planning: route-search work counted, and time measured (median of repeats).
      long baseGround = 0L;
      long curGround = 0L;
      for (String name : base.keySet()) {
         baseGround += base.get(name).surfaceCalls + base.get(name).clearCalls;
         curGround += cur.get(name).surfaceCalls + cur.get(name).clearCalls + cur.get(name).digSpots;
      }
      below("all: route-search work (ground checks and dig-route spots)", curGround, baseGround, 0.5);
      // The worst single tick, in deterministic work units (ground checks + dig-route spots + raycasts), not wall time.
      long baseWorst = 0L;
      long curWorst = 0L;
      String curWorstAt = "";
      for (String name : base.keySet()) {
         baseWorst = Math.max(baseWorst, base.get(name).workMax);
         if (cur.get(name).workMax > curWorst) {
            curWorst = cur.get(name).workMax;
            curWorstAt = name + " tick " + cur.get(name).workMaxTick;
         }
      }
      below("all: the most route-search and sight work in one tick", curWorst, baseWorst, 0.25);
      check("all: no tick does more than " + MAX_TICK_WORK + " units of route-search and sight work", curWorst <= MAX_TICK_WORK, curWorst + " (" + curWorstAt + ")");
      double baseNanos = 0.0;
      double curNanos = 0.0;
      double baseMixed = 0.0;
      double curMixed = 0.0;
      for (Scenario scenario : MineScenarios.all()) {
         double b = MineBench.measure(Miner.BASELINE, scenario, 3).timing().mean();
         double c = MineBench.measure(Miner.CURRENT, scenario, 3).timing().mean();
         baseNanos += b;
         curNanos += c;
         if (scenario.name().equals("mixed")) {
            baseMixed = b;
            curMixed = c;
         }
      }
      below("all: planner time per tick (sum of the scenarios' medians, ns)", curNanos, baseNanos, 0.8);
      below("mixed: planner time per tick (median, ns)", curMixed, baseMixed, 0.8);
   }

   /** Most route-search and sight work the current miner may do in one tick (the measured worst is about 48,000, in exposed). */
   static final long MAX_TICK_WORK = 60_000L;
   /** The seeds (added to each scenario's own) the coal checks are repeated on. */
   static final long[] MORE_SEEDS = {1000L, 2000L, 3000L, 4000L};

   static Scenario reseeded(Scenario scenario, long add) {
      return new Scenario(scenario.name(), scenario.description(), scenario.seed() + add, scenario.ticks(), scenario.builder());
   }

   /**
    * Both miners mine all the coal they can reach in the blocked layout well within the run, so
    * coal per minute there says little: compare how soon each gets its coal instead (the tick of
    * the n-th coal, n the smaller of the two totals), on the scenario's seed and four more.
    */
   static void blockedThroughput() {
      long baseSum = 0L;
      long curSum = 0L;
      for (long add : new long[]{0L, 1000L, 2000L, 3000L, 4000L}) {
         Scenario scenario = reseeded(MineScenarios.blocked(), add);
         MineSim.Metrics b = MineBench.once(Miner.BASELINE, scenario);
         MineSim.Metrics c = MineBench.once(Miner.CURRENT, scenario);
         int n = Math.min(b.coal, c.coal);
         int bt = n == 0 ? -1 : b.coalTicks.get(n - 1);
         int ct = n == 0 ? -1 : c.coalTicks.get(n - 1);
         check("blocked seed+" + add + ": as much coal as the baseline", c.coal >= b.coal, c.coal + " vs " + b.coal);
         check("blocked seed+" + add + ": coal number " + n + " no later than the baseline's", n > 0 && ct <= bt, ct + " vs " + bt + " ticks");
         baseSum += bt;
         curSum += ct;
      }
      below("blocked, 5 seeds: ticks to the n-th coal (summed)", curSum, baseSum, 0.85);
   }

   /** The coal and idle checks again with two other pickaxes (the timing columns are for the iron pickaxe only), and on more seeds with iron. */
   static void otherPickaxesAndSeeds() {
      for (MineSim.Pickaxe pick : List.of(MineSim.Pickaxe.diamondEfficiency5(), MineSim.Pickaxe.instant())) {
         for (Scenario scenario : MineScenarios.all()) {
            MineSim.Metrics b = MineBench.once(Miner.BASELINE, scenario, pick);
            MineSim.Metrics c = MineBench.once(Miner.CURRENT, scenario, pick);
            String what = scenario.name() + " (" + pick.name() + ")";
            beats(what + ": coal per minute, no regression", c.coalPerMinute(), b.coalPerMinute(), 1.0);
            below(what + ": idle %, no regression", c.idlePercent(), b.idlePercent(), 1.0);
            check(what + ": no more time stuck than the baseline", c.stuckTicks <= b.stuckTicks, c.stuckTicks + " vs " + b.stuckTicks + " ticks");
            check(what + ": ran to the end without stopping", !c.stopped, c.stopReason);
         }
      }
      for (long add : MORE_SEEDS) {
         for (Scenario plain : MineScenarios.all()) {
            Scenario scenario = reseeded(plain, add);
            MineSim.Metrics b = MineBench.once(Miner.BASELINE, scenario);
            MineSim.Metrics c = MineBench.once(Miner.CURRENT, scenario);
            beats(plain.name() + " seed+" + add + ": coal per minute, no regression", c.coalPerMinute(), b.coalPerMinute(), 1.0);
            check(plain.name() + " seed+" + add + ": no more time stuck than the baseline", c.stuckTicks <= b.stuckTicks, c.stuckTicks + " vs " + b.stuckTicks + " ticks");
         }
      }
   }

   /** Ticks from the door closing to the next coal broken, -1 when none. */
   static int recovery(MineSim.Metrics m, int closed) {
      if (closed <= 0) {
         return -1;
      }
      return m.coalTicks.stream().filter(t -> t > closed).findFirst().map(t -> t - closed).orElse(-1);
   }

   static Map<String, MineSim.Metrics> runAll(Supplier<Miner> miner) {
      Map<String, MineSim.Metrics> results = new LinkedHashMap<>();
      for (Scenario scenario : MineScenarios.all()) {
         try {
            results.put(scenario.name(), MineBench.once(miner, scenario));
         } catch (RuntimeException e) {
            check(miner.get().name() + " runs " + scenario.name() + " without an exception", false, e);
            e.printStackTrace(OUT);
         }
      }
      return results;
   }

   // ---------------------------------------------------------------- The simulator itself

   /** A controller for checking the simulator: does whatever {@code body} says each tick. */
   static class Scripted implements Miner {
      interface Script {
         void tick(MineWorld world, MineBody body, MineActions actions);
      }

      private final Script script;

      Scripted(Script script) {
         this.script = script;
      }

      public String name() {
         return "scripted";
      }

      public void setEvents(MineEvents events) {
      }

      public void start() {
      }

      public void tick(MineWorld world, MineBody body, MineActions actions) {
         this.script.tick(world, body, actions);
      }

      public void teleportedUp(MineActions actions) {
      }

      public void stopBreak(MineActions actions) {
      }

      public boolean breaking() {
         return false;
      }

      public BlockPos targetBlock() {
         return null;
      }

      public List<Vec3> path() {
         return List.of();
      }

      public int skippedCount() {
         return 0;
      }
   }

   /**
    * A flat stone floor (stood on at y 11) with a one-block step from x 20 on, cobblestone at
    * (10, 11, 12) and coal at (11, 11, 12) beside the player, who starts at (10.5, 11, 10.5) facing +x.
    */
   static Scenario flat(int ticks, MineSim.SimEvent... events) {
      return new Scenario("flat", "test floor", 1L, ticks, seed -> {
         SimWorld world = MineScenarios.newWorld();
         MineScenarios.box(world, 2, 10, 2, 40, 10, 40, MineScenarios.STONE);
         MineScenarios.box(world, 20, 11, 2, 40, 11, 40, MineScenarios.STONE);
         world.put(10, 11, 12, MineScenarios.COBBLE);
         world.put(11, 11, 12, MineScenarios.COAL);
         return new Scenario.Layout(world, new Vec3(10.5, 11.0, 10.5), -90.0F, List.of(events));
      });
   }

   static void simulatorChecks() {
      MineSim.Pickaxe pick = MineSim.Pickaxe.iron();
      check("the pickaxe is iron, speed 6", pick.tierSpeed() == 6.0F, pick.tierSpeed());
      Map<String, BlockState> blocks = new LinkedHashMap<>();
      blocks.put("stone", Blocks.STONE.defaultBlockState());
      blocks.put("cobblestone", Blocks.COBBLESTONE.defaultBlockState());
      blocks.put("coal ore", Blocks.COAL_ORE.defaultBlockState());
      blocks.put("deepslate coal ore", Blocks.DEEPSLATE_COAL_ORE.defaultBlockState());
      float[] hardness = {1.5F, 2.0F, 3.0F, 4.5F};
      int[] ticks = {8, 10, 15, 23};
      int i = 0;
      for (Map.Entry<String, BlockState> e : blocks.entrySet()) {
         float h = e.getValue().getDestroySpeed(SimWorld.emptyGetter(), BlockPos.ZERO);
         check("hardness of " + e.getKey() + " is " + hardness[i], h == hardness[i], h);
         check(e.getKey() + " breaks in " + ticks[i] + " ticks with the iron pickaxe", pick.ticksToBreak(e.getValue()) == ticks[i], pick.ticksToBreak(e.getValue()));
         i++;
      }
      check("bedrock cannot be broken", pick.ticksToBreak(Blocks.BEDROCK.defaultBlockState()) == Integer.MAX_VALUE, pick.ticksToBreak(Blocks.BEDROCK.defaultBlockState()));

      // Walking straight ahead (yaw -90 is +x) on flat ground: vanilla's 0.2158 blocks a tick, about 4.3 blocks/s.
      double[] speed = new double[2];
      MineSim walker = new MineSim(flat(40), new Scripted((w, b, a) -> {
         speed[0] = speed[1];
         speed[1] = b.position().x;
         a.steer(new Vec2(0.0F, 1.0F), true, false);
      }), pick);
      walker.run();
      double perTick = speed[1] - speed[0];
      check("walking speed is vanilla's 0.2158 blocks a tick", Math.abs(perTick - 0.2158) < 0.001, fmt(perTick * 20.0) + " blocks/s");
      check("walking stays on the floor", Math.abs(walker.pos.y - 11.0) < 1e-9 && walker.onGround, walker.pos);

      // Walking into the one-block step at x 20: stopped by it without jumping, up on it with a jump.
      MineSim noJump = new MineSim(flat(80), new Scripted((w, b, a) -> a.steer(new Vec2(0.0F, 1.0F), true, false)), pick);
      noJump.run();
      check("a full block stops a walk without a jump", Math.abs(noJump.pos.y - 11.0) < 1e-9 && Math.abs(noJump.pos.x - 19.7) < 1e-6, noJump.pos);
      MineSim jumper = new MineSim(flat(80), new Scripted((w, b, a) -> a.steer(new Vec2(0.0F, 1.0F), true, b.position().x > 19.0 && b.position().x < 20.0)), pick);
      jumper.run();
      check("a jump climbs the step", Math.abs(jumper.pos.y - 12.0) < 1e-9 && jumper.pos.x > 21.0, jumper.pos);

      // Breaking the cobblestone at (10, 11, 12) beside the player: start, then continue every tick.
      int[] broke = {-1};
      int[] calls = {0};
      BlockPos cobble = new BlockPos(10, 11, 12);
      MineSim breaker = new MineSim(flat(40), new Scripted((w, b, a) -> {
         if (broke[0] >= 0) {
            return;
         }
         if (calls[0]++ == 0) {
            a.startDestroy(cobble, Direction.NORTH);
         } else {
            a.continueDestroy(cobble, Direction.NORTH);
         }
         if (w.blocks().getBlockState(cobble).isAir()) {
            broke[0] = calls[0] - 1;
         }
      }), pick);
      breaker.run();
      check("cobblestone breaks after 10 continue calls following the start", broke[0] == 10, broke[0]);
      check("a broken block counts as filler", breaker.metrics.filler == 1, breaker.metrics.filler);

      // After a break the next 5 continue calls only count down; switching blocks restarts at 0.
      BlockPos coal = new BlockPos(11, 11, 12);
      int[] coalCalls = {0};
      int[] coalBroke = {-1};
      MineSim chain = new MineSim(flat(80), new Scripted((w, b, a) -> {
         if (!w.blocks().getBlockState(cobble).isAir()) {
            if (!a.destroying()) {
               a.startDestroy(cobble, Direction.NORTH);
            } else {
               a.continueDestroy(cobble, Direction.NORTH);
            }
            return;
         }
         if (coalBroke[0] < 0) {
            coalCalls[0]++;
            a.continueDestroy(coal, Direction.NORTH);
            if (w.blocks().getBlockState(coal).isAir()) {
               coalBroke[0] = coalCalls[0];
            }
         }
      }), pick);
      chain.run();
      check("after a break: 5 delay ticks, a restart, then 15 ticks for coal", coalBroke[0] == 5 + 1 + 15, coalBroke[0]);
      check("coal broken is counted as coal", chain.metrics.coal == 1, chain.metrics.coal);

      // Looking: pitch is clamped like Entity.setXRot.
      MineSim looker = new MineSim(flat(1), new Scripted((w, b, a) -> a.look(10.0F, 120.0F)), pick);
      looker.run();
      check("pitch is clamped to 90", looker.pitch == 90.0F && looker.yaw == 10.0F, looker.pitch);

      // Server teleports, as AutoFishClient.afterServerPosition: up 2+ resets, sideways 4+ stops.
      int[] resets = {0};
      MineSim teleported = new MineSim(flat(20, sim -> {
         if (sim.tickNumber() == 5) {
            sim.serverTeleport(new Vec3(10.5, 14.0, 10.5));
            return true;
         }
         return false;
      }), new Scripted((w, b, a) -> {
      }) {
         @Override
         public void teleportedUp(MineActions actions) {
            resets[0]++;
         }
      }, pick);
      teleported.run();
      check("an upward teleport of 3 blocks resets the miner", resets[0] == 1 && !teleported.stopped, resets[0]);
      MineSim moved = new MineSim(flat(20, sim -> {
         if (sim.tickNumber() == 5) {
            sim.serverTeleport(new Vec3(16.5, 11.0, 10.5));
            return true;
         }
         return false;
      }), new Scripted((w, b, a) -> {
      }), pick);
      moved.run();
      check("a sideways teleport of 6 blocks stops mining", moved.stopped, moved.stopReason);

      // A pickaxe that breaks in one hit: the start call breaks the block, and that counts as work (not idle), and as breaking for server events.
      MineSim.Pickaxe instant = MineSim.Pickaxe.instant();
      check("the instant pickaxe breaks stone, cobblestone and coal ore in one hit", instant.ticksToBreak(MineScenarios.STONE) == 1
         && instant.ticksToBreak(MineScenarios.COBBLE) == 1 && instant.ticksToBreak(MineScenarios.COAL) == 1, instant.ticksToBreak(MineScenarios.COAL));
      boolean[] seenBreaking = {false};
      MineSim oneHit = new MineSim(flat(2, sim -> {
         if (sim.tickNumber() == 1) {
            seenBreaking[0] = sim.breakingNow();
            return true;
         }
         return false;
      }), new Scripted((w, b, a) -> {
         if (!w.blocks().getBlockState(cobble).isAir()) {
            a.startDestroy(cobble, Direction.NORTH);
         }
      }), instant);
      oneHit.run();
      check("an instant break happens on the start call", oneHit.world.get(10, 11, 12).isAir() && oneHit.metrics.filler == 1, oneHit.metrics.filler);
      check("an instant break counts as break progress (not idle, not stuck)", oneHit.metrics.idleTicks == 1, oneHit.metrics.idleTicks + " idle of 2 ticks");
      check("an instant break counts as breaking for the server's events", seenBreaking[0], seenBreaking[0]);
      MineSim.Pickaxe diamond = MineSim.Pickaxe.diamondEfficiency5();
      check("diamond Efficiency V: stone in 2 ticks, coal ore in 3", diamond.ticksToBreak(MineScenarios.STONE) == 2 && diamond.ticksToBreak(MineScenarios.COAL) == 3,
         diamond.ticksToBreak(MineScenarios.STONE) + "/" + diamond.ticksToBreak(MineScenarios.COAL));
   }

   // ---------------------------------------------------------------- The miner

   static void behaviourChecks(String who, Map<String, MineSim.Metrics> runs, boolean baseline) {
      for (Scenario scenario : MineScenarios.all()) {
         MineSim.Metrics m = runs.get(scenario.name());
         check(who + ": " + scenario.name() + " ran to the end without stopping", m != null && !m.stopped && m.ticks == scenario.ticks(),
            m == null ? "no result" : m.stopReason);
      }
      MineSim.Metrics exposed = runs.get("exposed");
      if (exposed != null) {
         check(who + ": exposed coal is mined", exposed.coal >= 20, exposed.coal + " coal");
         check(who + ": the first exposed coal within 10 s", exposed.firstCoalTick > 0 && exposed.firstCoalTick <= 200, exposed.firstCoalSeconds() + " s");
         check(who + ": exposed coal is picked as coal", exposed.targetsByKind[MineEvents.Kind.COAL.ordinal()] >= 20, exposed.targetsByKind[0]);
      }
      MineSim.Metrics buried = runs.get("buried");
      if (buried != null) {
         check(who + ": buried coal is dug to (filler blocking it is mined)", buried.targetsByKind[MineEvents.Kind.BLOCKER.ordinal()] >= 10, buried.targetsByKind[1]);
         check(who + ": buried coal is mined", buried.coal >= 5, buried.coal + " coal");
      }
      MineSim.Metrics noCoal = runs.get("nocoal");
      if (noCoal != null) {
         check(who + ": with no coal, nothing but filler is mined", noCoal.coal == 0 && noCoal.otherBroken == 0, noCoal.coal + "/" + noCoal.otherBroken);
         check(who + ": with no coal the stone/cobblestone fallback keeps mining", noCoal.filler >= 30, noCoal.filler + " filler in 3 min");
         check(who + ": the fallback still mines in the last minute", noCoal.lastBreakTick > noCoal.ticks - 1200, "last break at tick " + noCoal.lastBreakTick);
      }
      MineSim.Metrics blocked = runs.get("blocked");
      if (blocked != null) {
         int closed = closedDoorTick(blocked);
         long after = blocked.coalTicks.stream().filter(t -> t > closed).count();
         check(who + ": blocked path: the server closed the door on the way", closed > 0, closed);
         check(who + ": blocked path: the walk stalled and was planned again", blocked.replans >= 1, blocked.replans + " replans, " + blocked.stuckEpisodes + " stuck episodes");
         check(who + ": blocked path: coal is mined after the route was cut", after >= 5, after + " coal");
      }
      for (String name : List.of("reset-walk", "reset-mine")) {
         MineSim.Metrics reset = runs.get(name);
         if (reset == null) {
            continue;
         }
         check(who + ": " + name + ": the mine was reset once", reset.resetTicks.size() == 1, reset.resetTicks);
         check(who + ": " + name + ": the reset cleared target, route and skipped blocks", reset.clearedByReset.equals(List.of(true)), reset.clearedByReset);
         int toTarget = reset.resumeToTarget.isEmpty() ? -1 : reset.resumeToTarget.getFirst();
         check(who + ": " + name + ": no search in the " + CoalMiner.RESET_SETTLE_TICKS + " ticks after the reset", toTarget > CoalMiner.RESET_SETTLE_TICKS, toTarget);
         check(who + ": " + name + ": a new target within 3 s of the reset", toTarget > 0 && toTarget <= 60, toTarget);
         if (baseline) {
            check(who + ": " + name + ": the search runs in the 7th tick after the reset (1.14.3)", toTarget == CoalMiner.RESET_SETTLE_TICKS + 1, toTarget);
         }
         int toBreak = reset.resumeToBreak.isEmpty() ? -1 : reset.resumeToBreak.getFirst();
         check(who + ": " + name + ": a block is broken within 10 s of the reset", toBreak > 0 && toBreak <= 200, toBreak);
         int resetTick = reset.resetTicks.getFirst();
         long coalAfter = reset.coalTicks.stream().filter(t -> t > resetTick).count();
         check(who + ": " + name + ": coal is mined after the reset", coalAfter >= 10, coalAfter);
      }
      MineSim.Metrics mixed = runs.get("mixed");
      if (mixed != null) {
         check(who + ": mixed mine: coal is mined", mixed.coal >= 20, mixed.coal);
         check(who + ": mixed mine: busy (moving or breaking) at least a quarter of the time", mixed.idlePercent() <= 75.0, fmt(mixed.idlePercent()) + "% idle");
      }
   }

   /**
    * Fluids and blocks that hurt: a stone pocket (feet at y 11) with buried coal six blocks east;
    * the cell east of the pocket at feet height holds lava, water or fire (stone above it), or
    * the ground there is magma (stone in the body's cells). The 1.14.3 miner only walked routes
    * that keep out of these (WalkPath.unsafe / hazard); the dig routes must too (the simulator
    * gives lava no damage, so the check is on where the body goes).
    */
   static void hazardChecks() {
      BlockState stone = MineScenarios.STONE;
      record Case(String name, BlockState feet, BlockState ground) {
      }
      List<Case> cases = List.of(new Case("lava", Blocks.LAVA.defaultBlockState(), stone), new Case("water", Blocks.WATER.defaultBlockState(), stone),
         new Case("fire", Blocks.FIRE.defaultBlockState(), stone), new Case("magma", stone, Blocks.MAGMA_BLOCK.defaultBlockState()));
      for (Case c : cases) {
         for (Supplier<Miner> miner : List.of(Miner.BASELINE, Miner.CURRENT)) {
            int[] inside = {0};
            Scenario scenario = new Scenario("hazard-" + c.name, "pocket beside " + c.name, 1L, 1200, seed -> {
               SimWorld w = MineScenarios.newWorld();
               MineScenarios.box(w, 4, 4, 4, 40, 20, 40, MineScenarios.BEDROCK);
               MineScenarios.box(w, 5, 5, 5, 39, 19, 39, stone);
               MineScenarios.box(w, 20, 11, 20, 20, 12, 20, MineScenarios.AIR);
               w.put(21, 11, 20, c.feet);
               w.put(21, 10, 20, c.ground);
               MineScenarios.box(w, 27, 11, 20, 28, 12, 21, MineScenarios.COAL);
               MineSim.SimEvent watch = sim -> {
                  // Any cell the body overlaps holds the hazard, or the ground under it is magma.
                  net.minecraft.world.phys.AABB box = sim.box().deflate(1.0E-3);
                  boolean hit = false;
                  for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY - 0.01, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
                     BlockState at = sim.world.get(p.getX(), p.getY(), p.getZ());
                     if (p.getY() < Math.floor(box.minY) ? sim.onGround && WalkPath.hazard(at) : WalkPath.unsafe(at)) {
                        hit = true;
                     }
                  }
                  if (hit) {
                     inside[0]++;
                  }
                  return false;
               };
               return new Scenario.Layout(w, new Vec3(20.5, 11.0, 20.5), 270.0F, List.of(watch));
            });
            MineSim.Metrics m = MineBench.once(miner, scenario);
            check(miner.get().name() + ": " + c.name + " beside the pocket: the body never goes into it or onto it", inside[0] == 0,
               inside[0] + " ticks, " + m.coal + " coal, " + m.filler + " filler");
         }
      }
   }

   /**
    * A break the server undoes without telling the miner's block hook: in the game, the server's
    * block update for a rejected break can arrive while the client still shows its predicted air
    * (the hook then reads air), and the block comes back a tick later through syncBlockState (the
    * mod hooks that too, but the miner must not depend on it), which moves the player back to
    * where the break was made if the block would now hold the player. Here the first stone or
    * cobblestone the miner breaks from a given tick on is reported changed the next tick (still air)
    * and silently put back the tick after. The miner must keep working (a block broken within
    * 3 s), not get stuck, and give up nothing but the one target the undone block cut off (its
    * sight line or route). (Coal totals are not compared: a few ticks' difference sends the miner down another,
    * equally valid way through the mine, so totals differ either way.)
    */
   static final int[] UNDO_FROM = {400, 1000, 1600, 2200, 2800};

   /** The tick of the first block of any kind broken after {@code tick}, or MAX_VALUE. */
   static int firstBreakAfter(MineSim.Metrics m, int tick) {
      return m.breakTicks.stream().filter(t -> t > tick).findFirst().orElse(Integer.MAX_VALUE);
   }

   static void rollbackChecks() {
      for (Scenario plain : List.of(MineScenarios.buried(), MineScenarios.mixed())) {
       for (int from : UNDO_FROM) {
         int[] undone = {-1};
         int[] rebroken = {-1};
         BlockPos[] where = {null};
         BlockState[] was = {null};
         Vec3[] breakPos = {null};
         Scenario undo = new Scenario(plain.name() + "-undo", "a break undone silently", plain.seed(), plain.ticks(), seed -> {
            Scenario.Layout layout = plain.builder().apply(seed);
            List<MineSim.SimEvent> events = new java.util.ArrayList<>(layout.events());
            events.add(sim -> {
               if (where[0] == null) {
                  if (sim.tickNumber() >= from && sim.lastBrokenTick == sim.tickNumber() - 1 && sim.lastBrokenState != null
                     && (sim.lastBrokenState.is(Blocks.STONE) || sim.lastBrokenState.is(Blocks.COBBLESTONE))) {
                     where[0] = sim.lastBroken;
                     was[0] = sim.lastBrokenState;
                     breakPos[0] = sim.position();
                     // The server's update arrives while the prediction is pending: the hook fires, the client still shows air.
                     sim.miner.blockChanged(where[0], sim.world.get(where[0].getX(), where[0].getY(), where[0].getZ()));
                  }
                  return false;
               }
               if (undone[0] < 0) {
                  // The answer to the break: the block comes back, with no notice to the miner.
                  BlockPos p = where[0];
                  sim.world.put(p.getX(), p.getY(), p.getZ(), was[0]);
                  if (sim.box().intersects(new net.minecraft.world.phys.AABB(p))) {
                     // As syncBlockState: a block put back where the player now is moves the player back to where the break was made.
                     sim.snapTo(breakPos[0]);
                  }
                  undone[0] = sim.tickNumber() + 1;
                  sim.metrics.log().add(undone[0] + " server undid the break of " + p.toShortString());
                  return false;
               }
               if (sim.world.get(where[0].getX(), where[0].getY(), where[0].getZ()).isAir()) {
                  rebroken[0] = sim.tickNumber();
                  return true;
               }
               return false;
            });
            return new Scenario.Layout(layout.world(), layout.spawn(), layout.yaw(), events, layout.refill());
         });
         MineSim.Metrics m = MineBench.once(Miner.CURRENT, undo);
         int at = undone[0];
         String undoneAt = where[0] == null ? "" : where[0].toShortString();
         List<String> skips = m.log().stream().filter(l -> l.contains(" skip ")).filter(l -> {
            int t = Integer.parseInt(l.substring(0, l.indexOf(' ')));
            return t >= at && t <= at + 200;
         }).toList();
         int again = rebroken[0] < 0 ? -1 : rebroken[0] - at;
         int nextAny = firstBreakAfter(m, at);
         String name = plain.name() + " (undo from tick " + from + ")";
         check("current: " + name + ": keeps working: a block broken within 3 s of a break the server undid silently", at > 0 && nextAny - at <= 60,
            "undone at tick " + at + " (" + undoneAt + "), next block " + (nextAny - at) + " ticks later, the undone block broken again after " + again);
         check("current: " + name + ": after the undo, the undone block is not given up, and at most the one target it cut off is", at > 0
            && skips.size() <= 1 && skips.stream().noneMatch(l -> l.contains(" skip " + undoneAt + " ")), skips);
         check("current: " + name + ": not stuck after the undo", m.stuckTicks == 0, m.stuckTicks + " ticks stuck");
       }
      }
   }

   static int closedDoorTick(MineSim.Metrics m) {
      for (String line : m.log()) {
         if (line.endsWith("server closed door A")) {
            return Integer.parseInt(line.substring(0, line.indexOf(' ')));
         }
      }
      return -1;
   }
}
