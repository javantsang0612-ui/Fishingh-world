package io.github.worldautofish;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * The F7 coal miner: picks a block, walks to a spot it can be mined from, aims at it and breaks
 * it. Runs once per client tick through {@link MineWorld}, {@link MineBody} and
 * {@link MineActions}, so the same code runs in the game (AutoFishClient's adapters) and in the
 * offline mine simulator.
 *
 * <p><b>Picking a target.</b> Every candidate gets an estimate of the ticks it takes: walking to a
 * spot it can be mined from (or turning to it, whichever is longer), the game's break time for the
 * block with the held tool, and for buried coal the stone and cobblestone to dig through first.
 * Visible coal and buried coal are weighed together (coal with more coal beside it counts for
 * more), so the coal that comes quickest wins, and coal that can be mined without moving (the next
 * block of a vein) is taken straight after the last. Candidates are checked in order of their
 * estimate and only as far as one could still beat the best found (raycasts only for those within
 * reach, at most a few route searches a tick). Only when no coal can be mined or dug to is stone
 * or cobblestone mined (the 1.14.3 fallback), the quickest first. A target is kept until it is
 * gone or given up; while walking to it, a much better target that can be mined from where the
 * player is takes over.
 *
 * <p><b>Buried coal.</b> Coal that cannot be mined from where the player is gets one search a pick
 * for all of it at once ({@link DigRoute}): over the grid, walking where the body fits and digging
 * stone, cobblestone and coal where it does not, to the first spot the coal can be dug to from.
 * The route is followed block by block (each block is a normal target, aimed at and broken as
 * any other) and kept while the player is on it, so a dig toward a vein is not dropped halfway.
 * The same search gets a player out of a hole or tunnel it dug when no walk leads anywhere. It
 * never digs the block the player stands on, nor one below the feet that would leave no way to
 * step off.
 *
 * <p><b>What it knows.</b> The blocks around the player are kept in a {@link MineGrid}, updated
 * from block changes, so a pick needs no scan; routes found are kept for the targets they lead to
 * and dropped when a block along them changes, and targets no route reached are not searched again
 * for a while.
 *
 * <p><b>Walking.</b> Routes come from one search that walks toward the block and stops at the
 * first spot it can be mined from ({@link WalkPath#toStand}), and are followed smoothly
 * ({@link PathSteering#follow}). The walk stops as soon as the block can be mined from where the
 * player stands on the ground (not in the air: a block broken mid-jump goes five times slower).
 * Near the block the player already looks at it; once it can be mined the player stops where it
 * is (no slide on past the spot). A walk that makes no headway, or a route a block change cut, is
 * planned again from where the player is; after two re-plans the target is skipped for a while and
 * the next one is taken.
 *
 * <p><b>Breaking.</b> The player turns at the mod's usual rate and starts once the crosshair is on
 * the block and the aim has settled; it keeps hitting while the crosshair stays on it. After a
 * break the game ignores the attack key for five ticks (MultiPlayerGameMode's destroy delay):
 * that time is spent turning to the next block, holding the key as a player would.
 */
public final class CoalMiner {
   /** Ticks to wait after an upward server teleport (a mine reset) before looking again. */
   public static final int RESET_SETTLE_TICKS = 6;
   /** Ticks to wait after searches that found nothing, one after another (then the last again). */
   private static final int[] EMPTY_WAITS = {4, 8, 12};
   /** Game ticks a given-up block is left alone. */
   static final long SKIP_TICKS = 100L;
   /** Game ticks a block no route reached is not searched again (unless the player moves or blocks near it change). */
   private static final long UNREACHABLE_TICKS = 100L;
   /** Ticks of aiming and breaking before a target is given up. */
   static final int MAX_ATTEMPT_TICKS = 200;
   /** Stalled or cut walks re-planned before the target is given up. */
   static final int MAX_REPLANS = 2;
   /** The game's destroy delay after a block breaks. */
   private static final int DESTROY_DELAY = 5;
   /** Route searches a tick at most, and the spots each may search and test. */
   private static final int ROUTES_PER_TICK = 2;
   private static final int ROUTE_BUDGET = 500;
   /** Digging spots for buried coal are rarer: a smaller search, so a miss costs little. */
   private static final int DIG_ROUTE_BUDGET = 200;
   private static final int ROUTE_TESTS = 20;
   /** Search budget for a route to coal remembered from further away (searched one per tick; most fail where something is in the way, and a failed search uses its whole budget). */
   private static final int REMEMBERED_ROUTE_BUDGET = 250;
   /** How much further than the block (horizontally) a route search may go. */
   private static final double ROUTE_SLACK = 5.0;
   /** Grid cells read again every tick (a full pass in about 9 seconds). */
   private static final int VERIFY_PER_TICK = 64;
   /** Ticks after its own break that the miner reads the block again (the server's answer has come by then), and how many it keeps track of. */
   static final int[] RECHECK_AFTER_BREAK = {8, 30};
   private static final int MAX_RECHECKS = 64;
   /** Candidates checked exactly in one pick at most. */
   private static final int MAX_EXACT = 160;
   /** Buried coal further than this from the eye is not dug toward (picked again when closer). */
   private static final double DIG_RANGE = 9.0;
   /** Reach kept in hand when choosing to mine from where the player is, and when walking stops. */
   private static final double ENTER_MARGIN = 0.25;
   /** Aim error (degrees) at which the aim counts as settled. */
   private static final float SETTLE_DEGREES = 3.0F;
   /** Heading changes smaller than this are not turned for while walking (no wobbling). */
   private static final float WALK_DEADBAND = 2.5F;
   /** Ticks without headway before a walk is planned again. */
   private static final int STALL_TICKS = 14;
   /** Ticks at the end of a route before it is planned again. */
   private static final int END_TICKS = 6;
   /** Ticks between looks for a better target while walking. */
   private static final int RECHECK_TICKS = 10;
   /** A target that can be mined from where the player stands takes over a walk when its estimate is below this share of what is left. */
   private static final double SWITCH_SHARE = 0.55;
   /** Estimates for the coal last mined or dug toward are scaled by this, so a dig is not dropped for one just as good. */
   private static final double KEEP_GOAL = 0.8;
   /** Within this of the block (eye to its middle), the player looks at it while walking. */
   private static final double PRE_AIM_DISTANCE = 2.0;
   private static final long NO_GOAL = Long.MIN_VALUE;
   /** How much more coal with other coal beside it counts (per neighbour, up to two). */
   private static final double NEIGHBOUR_VALUE = 0.4;
   /** Spots a dig route search may take, and the coal it is tried for at most in one pick. */
   private static final int DIG_SEARCH_BUDGET = 600;
   private static final int DIG_GOALS = 3;
   /** Buried coal a dig route search heads for at most (the best by estimate). */
   private static final int MAX_DIG_GOALS = 48;

   private final MineGrid grid = new MineGrid();
   private final MineGrid.Listener onChange = this::changed;
   private Target target;
   private final Long2LongOpenHashMap skipped = new Long2LongOpenHashMap();
   private final Long2ObjectOpenHashMap<Route> routes = new Long2ObjectOpenHashMap<>();
   private final Long2ObjectOpenHashMap<Miss> unreachable = new Long2ObjectOpenHashMap<>();
   /** Coal no dig route reached (from about where the player was). */
   private final Long2ObjectOpenHashMap<Miss> undiggable = new Long2ObjectOpenHashMap<>();
   /** The dig route being followed, and the coal it leads to. */
   private DigRoute dig;
   private final DigRoute.Search digSearcher = new DigRoute.Search();
   private long digGoal = NO_GOAL;
   private boolean breaking;
   private int attemptTicks;
   private int missTicks;
   private int wait;
   private int emptySearches;
   private int settle;
   /** Destroy-delay ticks the game still has to count down (the miner's own count of them). */
   private int delayLeft;
   private boolean mining;
   private List<Vec3> path = List.of();
   private int step;
   private boolean pathDirty;
   private int replans;
   private int stallStep;
   private double stallBest;
   private int stallTicks;
   private int endTicks;
   private int recheckIn;
   private long lastGoal = NO_GOAL;
   private int routesLeft;
   /** The dig route search of the current pick has been made, and what it found. */
   private boolean digSearched;
   private Target digFound;
   private double digChosenEnd;
   private int digChosen;
   private boolean deferred;
   /** Planning only blocks within reach (the look for a better target while walking). */
   private boolean nearOnly;
   /** Visibility of the target from the eye it was last checked from. */
   private Vec3 seenFrom;
   private double seenMargin;
   private BlockHitResult seen;
   /** What the last {@link #workable} check found: the block to break, where to aim, blocks to dig. */
   private BlockPos standBlock;
   private BlockHitResult standHit;
   private int standDig;
   private MineEvents.Kind standKind;
   /** Times each block was given up on (each time it is left alone longer). */
   private final Long2IntOpenHashMap skipCounts = new Long2IntOpenHashMap();
   private final List<Candidate> candidates = new ArrayList<>();
   /**
    * Blocks the miner broke, read again {@link #RECHECK_AFTER_BREAK} ticks later (BlockPos.asLong,
    * with the game time due): a break the server undid shows up even if the undo was not reported.
    */
   private final LongArrayList rechecks = new LongArrayList();
   private double coalTicks;
   private long feetCell;
   private double fillerTicks;
   private MineEvents events = MineEvents.NONE;

   public void setEvents(MineEvents events) {
      this.events = events == null ? MineEvents.NONE : events;
   }

   /** F7 switched mining on (after a stop, which cleared the state). */
   public void start() {
      this.wait = 0;
      this.settle = 0;
   }

   /** A block break is being held, so the game must not cancel it between ticks. */
   public boolean breaking() {
      return this.breaking;
   }

   /** The block being worked on, or null. */
   public BlockPos targetBlock() {
      return this.target == null ? null : this.target.block;
   }

   /** The route being walked (empty when none). */
   public List<Vec3> path() {
      return this.path;
   }

   /** Blocks given up on and left alone for now. */
   public int skippedCount() {
      return this.skipped.size();
   }

   /** Ticks left before the next search (only counts down while there is no target). */
   public int delay() {
      return Math.max(this.wait, this.settle);
   }

   /** A block in the world changed (or may have): what depended on it is checked again next tick. */
   public void blockChanged(BlockPos pos) {
      this.grid.markDirty(pos);
   }

   /** A chunk column was received again or unloaded: its blocks near the player are read again next tick. */
   public void chunkChanged(int chunkX, int chunkZ) {
      this.grid.markChunk(chunkX, chunkZ);
   }

   /** Forgets the target, its route, the skipped blocks and everything known of the blocks around (mining off, world left, player changed). */
   public void reset(MineActions actions) {
      this.clearTarget(actions);
      this.skipped.clear();
      this.skipCounts.clear();
      this.grid.clear();
      this.rechecks.clear();
      this.routes.clear();
      this.unreachable.clear();
      this.undiggable.clear();
      this.dig = null;
      this.digGoal = NO_GOAL;
      this.wait = 0;
      this.emptySearches = 0;
      this.delayLeft = 0;
      this.lastGoal = NO_GOAL;
   }

   /** An upward server teleport of two blocks or more in the same world: the mine was reset. */
   public void teleportedUp(MineActions actions) {
      this.reset(actions);
      this.settle = RESET_SETTLE_TICKS;
      this.events.resetByTeleport();
   }

   /** Lets go of a block being broken (a screen opened, the game paused, an item in use). */
   public void stopBreak(MineActions actions) {
      if (this.breaking) {
         actions.stopDestroy();
      }
      this.breaking = false;
   }

   /** One client tick of mining (the caller has checked the pickaxe and that no item is in use). */
   public void tick(MineWorld world, MineBody body, MineActions actions) {
      if (!this.rechecks.isEmpty()) {
         long time = world.gameTime();
         for (int i = 0; i < this.rechecks.size(); ) {
            if (this.rechecks.getLong(i + 1) <= time) {
               this.grid.markDirty(BlockPos.of(this.rechecks.getLong(i)));
               this.rechecks.removeElements(i, i + 2);
            } else {
               i += 2;
            }
         }
      }
      this.grid.flush(world, this.onChange);
      if (this.settle > 0) {
         this.settle--;
         return;
      }
      this.grid.follow(world, body.position());
      this.grid.verify(world, VERIFY_PER_TICK, this.onChange);
      long now = world.gameTime();
      if (!this.skipped.isEmpty()) {
         this.skipped.values().removeIf(until -> until <= now);
      }
      this.routesLeft = ROUTES_PER_TICK;

      if (this.target != null && !this.stillThere()) {
         this.events.targetGone(this.target.block);
         this.clearTarget(actions);
      }
      if (this.target == null) {
         if (this.wait > 0) {
            this.wait--;
            this.burnDelay(world, body, actions);
            return;
         }
         if (!this.choose(world, body)) {
            this.burnDelay(world, body, actions);
            return;
         }
      } else if (!this.mining && --this.recheckIn <= 0) {
         this.recheckIn = RECHECK_TICKS;
         this.lookForBetter(world, body, actions);
      }
      this.work(world, body, actions);
   }

   // ---------------------------------------------------------------- Picking

   /** Picks the next target; false when there is none (yet). */
   private boolean choose(MineWorld world, MineBody body) {
      this.deferred = false;
      Target next = this.plan(world, body, true);
      if (next == null) {
         if (!this.deferred) {
            // Nothing to mine: look again in a while (sooner the first times).
            this.events.noTarget();
            this.wait = EMPTY_WAITS[Math.min(this.emptySearches++, EMPTY_WAITS.length - 1)];
         }
         return false;
      }
      this.emptySearches = 0;
      this.setTarget(next);
      return true;
   }

   private void setTarget(Target next) {
      this.target = next;
      this.path = next.path;
      this.step = 0;
      this.pathDirty = false;
      this.replans = 0;
      this.stallStep = -1;
      this.stallTicks = 0;
      this.endTicks = 0;
      this.attemptTicks = 0;
      this.missTicks = 0;
      this.mining = false;
      this.recheckIn = RECHECK_TICKS;
      this.seenFrom = null;
      if (next.goal != NO_GOAL) {
         this.lastGoal = next.goal;
      }
      if (next.digRoute != null) {
         this.dig = next.digRoute;
         this.digGoal = next.goal;
      }
      this.seenMargin = -1.0;
      // A block dug on the way to buried coal is reported as such (stone mined for its own sake is the fallback).
      MineEvents.Kind reported = next.kind == MineEvents.Kind.FILLER && next.goal != NO_GOAL ? MineEvents.Kind.BLOCKER : next.kind;
      this.events.targetChosen(next.block, reported, next.path.size());
   }

   /**
    * The best target now: coal (visible, or the first stone/cobblestone in the way to buried coal),
    * else stone or cobblestone. {@code routes}: route searches allowed (false: only blocks that can
    * be mined from where the player is).
    */
   private Target plan(MineWorld world, MineBody body, boolean routes) {
      this.nearOnly = !routes;
      Vec3 eye = body.eyePosition();
      // Mid-jump, the cell the player will land in (the one dig routes start from and are followed by).
      Vec3 feetPos = this.routeStart(body);
      this.feetCell = BlockPos.asLong(Mth.floor(feetPos.x), Mth.floor(feetPos.y + 1.0E-3), Mth.floor(feetPos.z));
      BlockPos at = BlockPos.containing(body.position());
      this.coalTicks = ticksToBreak(body, Blocks.COAL_ORE.defaultBlockState(), at);
      this.fillerTicks = (ticksToBreak(body, Blocks.STONE.defaultBlockState(), at) + ticksToBreak(body, Blocks.COBBLESTONE.defaultBlockState(), at)) / 2.0;
      this.candidates.clear();
      double digRange = DIG_RANGE * DIG_RANGE;
      double reach = body.reach();
      BlockPos.MutableBlockPos coalPos = new BlockPos.MutableBlockPos();
      // The nearest buried coal further than DIG_RANGE (not a candidate): dug toward when no other coal is left nearby.
      long beyond = NO_GOAL;
      double beyondSqr = Double.POSITIVE_INFINITY;
      for (LongIterator it = this.grid.coal().iterator(); it.hasNext(); ) {
         long coal = it.nextLong();
         int x = BlockPos.getX(coal);
         int y = BlockPos.getY(coal);
         int z = BlockPos.getZ(coal);
         if (!this.grid.inScan(x, y, z) || this.skipped.containsKey(coal)) {
            continue;
         }
         double value = 1.0 + NEIGHBOUR_VALUE * Math.min(2, this.grid.coalAround(x, y, z));
         if (this.grid.exposed(x, y, z)) {
            this.addCandidate(eye, body, coal, MineEvents.Kind.COAL, 0.0, value, this.coalTicks, 0.0);
            continue;
         }
         double distanceSqr = eye.distanceToSqr(x + 0.5, y + 0.5, z + 0.5);
         if (distanceSqr > digRange) {
            if (distanceSqr < beyondSqr) {
               beyondSqr = distanceSqr;
               beyond = coal;
            }
            continue;
         }
         // Buried: at least one block to dig first (from here, the blocks on the line of sight).
         int blocks = 1;
         if (distanceSqr <= reach * reach) {
            int line = this.grid.dig(eye, coalPos.set(x, y, z));
            if (line > 0) {
               blocks = line;
            }
         }
         this.addCandidate(eye, body, coal, MineEvents.Kind.BLOCKER, digAfter(blocks), value, this.fillerTicks, 0.0);
      }
      // The buried coal that looked quickest, should none of it be workable now, and the coal to
      // dig a way to when no walk reaches any.
      long nearest = NO_GOAL;
      double nearestScore = Double.POSITIVE_INFINITY;
      long[] goals = new long[DIG_GOALS];
      double[] goalScores = new double[DIG_GOALS];
      java.util.Arrays.fill(goals, NO_GOAL);
      java.util.Arrays.fill(goalScores, Double.POSITIVE_INFINITY);
      for (Candidate candidate : this.candidates) {
         if (candidate.kind == MineEvents.Kind.BLOCKER && candidate.score < nearestScore) {
            nearestScore = candidate.score;
            nearest = candidate.key;
         }
         double score = candidate.key == this.digGoal ? 0.0 : candidate.score;
         for (int i = 0; i < DIG_GOALS; i++) {
            if (score < goalScores[i]) {
               System.arraycopy(goals, i, goals, i + 1, DIG_GOALS - 1 - i);
               System.arraycopy(goalScores, i, goalScores, i + 1, DIG_GOALS - 1 - i);
               goals[i] = candidate.key;
               goalScores[i] = score;
               break;
            }
         }
      }
      if (nearest == NO_GOAL) {
         // All the coal left nearby is further than DIG_RANGE: dig a way to the nearest of it
         // (else the fallback below only mines stone around the player, which can take very long
         // to bring it within range).
         nearest = beyond;
         if (goals[0] == NO_GOAL) {
            goals[0] = beyond;
         }
      }
      Target best = this.evaluate(world, body, routes);
      if (best == null && !this.deferred && routes) {
         // No walk reaches any coal (a player down a hole or tunnel it dug, coal deeper than
         // reach): dig a way to the nearest.
         best = this.digTarget(world, body, goals);
      }
      if (best == null && !this.deferred && routes && !this.grid.remembered().isEmpty()) {
         // Nothing near: coal seen earlier further away (walked away from, left behind).
         this.candidates.clear();
         this.routesLeft = Math.min(this.routesLeft, 1);
         for (LongIterator it = this.grid.remembered().iterator(); it.hasNext(); ) {
            long coal = it.nextLong();
            if (!this.skipped.containsKey(coal)) {
               this.addCandidate(eye, body, coal, MineEvents.Kind.COAL, 0.0, 1.0, this.coalTicks, 0.0);
            }
         }
         best = this.evaluate(world, body, routes);
      }
      if (best == null && !this.deferred && routes) {
         // No coal to mine or dig to from anywhere near: stone and cobblestone, a layer at a time
         // from the top, and toward the nearest buried coal when there is some, so the digging
         // brings it within reach.
         this.candidates.clear();
         int floor = Mth.floor(body.position().y + 1.0E-3) - 1;
         for (LongIterator it = this.grid.exposedFiller().iterator(); it.hasNext(); ) {
            long filler = it.nextLong();
            if (!this.skipped.containsKey(filler)) {
               double extra = 4.0 * Math.max(0, floor - BlockPos.getY(filler));
               if (nearest != NO_GOAL) {
                  double gx = BlockPos.getX(filler) - BlockPos.getX(nearest);
                  double gy = BlockPos.getY(filler) - BlockPos.getY(nearest);
                  double gz = BlockPos.getZ(filler) - BlockPos.getZ(nearest);
                  extra += 1.5 * Math.sqrt(gx * gx + gy * gy + gz * gz);
               }
               this.addCandidate(eye, body, filler, MineEvents.Kind.FILLER, 0.0, 1.0, this.fillerTicks, extra);
            }
         }
         best = this.evaluate(world, body, routes);
      }
      return best;
   }

   /**
    * Where no walk reaches any coal: the next block of a dig route to one of {@code goals} (coal
    * visible or not). Null when there is none.
    */
   private Target digTarget(MineWorld world, MineBody body, long[] goals) {
      int count = 0;
      while (count < goals.length && goals[count] != NO_GOAL) {
         count++;
      }
      Vec3 feet = body.position();
      LongArrayList open = new LongArrayList();
      for (int i = 0; i < count; i++) {
         Miss miss = this.undiggable.get(goals[i]);
         if (miss == null || world.gameTime() >= miss.until || miss.from.distanceToSqr(feet) > 9.0) {
            open.add(goals[i]);
         }
      }
      double[] scales = new double[open.size()];
      java.util.Arrays.fill(scales, 1.0);
      return this.digSearch(world, body, open.toLongArray(), scales);
   }

   /**
    * Buried coal reached by walking and digging (once a pick, for all buried coal at once): the
    * route being followed while the player is on it, else the best new one. The target is the
    * next block to dig with the walk to the spot it is dug from, or once nothing is left in the
    * way, the walk to the spot the coal is dug to from. Null when there is none.
    */
   private Target digBest(MineWorld world, MineBody body) {
      if (this.digSearched) {
         return this.digFound;
      }
      this.digSearched = true;
      if (this.dig != null && !this.skipped.containsKey(this.digGoal)) {
         this.digFound = this.digStep(world, body, this.dig, this.digGoal, this.scaleOf(this.digGoal, 1.0));
         if (this.digFound != null) {
            return this.digFound;
         }
         this.dig = null;
      }
      // The buried coal to head for: the best by estimate, not given up on nor missed from here lately.
      List<Candidate> buried = new ArrayList<>();
      Vec3 feet = body.position();
      long now = world.gameTime();
      for (Candidate candidate : this.candidates) {
         if (candidate.kind != MineEvents.Kind.BLOCKER) {
            continue;
         }
         Miss miss = this.undiggable.get(candidate.key);
         if (miss != null) {
            if (now < miss.until && miss.from.distanceToSqr(feet) <= 9.0) {
               continue;
            }
            this.undiggable.remove(candidate.key);
         }
         buried.add(candidate);
      }
      if (buried.size() > MAX_DIG_GOALS) {
         buried.sort(null);
         buried = buried.subList(0, MAX_DIG_GOALS);
      }
      long[] goals = new long[buried.size()];
      double[] scales = new double[buried.size()];
      for (int i = 0; i < goals.length; i++) {
         goals[i] = buried.get(i).key;
         scales[i] = this.scaleOf(goals[i], buried.get(i).value);
      }
      this.digFound = this.digSearch(world, body, goals, scales);
      return this.digFound;
   }

   private double scaleOf(long coal, double value) {
      return (coal == this.lastGoal ? KEEP_GOAL : 1.0) / value;
   }

   /** One search for the quickest dig route to any of {@code goals} (estimates scaled by {@code scales}); the target for its first part. */
   private Target digSearch(MineWorld world, MineBody body, long[] goals, double[] scales) {
      if (goals.length == 0) {
         return null;
      }
      Vec3 feet = body.position();
      DigRoute route = this.findDig(body, goals, scales);
      Target next = null;
      if (route != null) {
         long goal = goals[route.goal];
         next = this.digStep(world, body, route, goal, scales[route.goal]);
         if (next == null) {
            this.undiggable.put(goal, new Miss(feet, world.gameTime() + UNREACHABLE_TICKS));
         }
      } else {
         for (long goal : goals) {
            this.undiggable.put(goal, new Miss(feet, world.gameTime() + UNREACHABLE_TICKS));
         }
      }
      return next;
   }

   /** The quickest dig route (walk and dig) from where the player is to a spot one of the coal in {@code goals} can be dug to from. */
   private DigRoute findDig(MineBody body, long[] goals, double[] scales) {
      int n = goals.length;
      double[] cx = new double[n];
      double[] cy = new double[n];
      double[] cz = new double[n];
      for (int i = 0; i < n; i++) {
         cx[i] = BlockPos.getX(goals[i]) + 0.5;
         cy[i] = BlockPos.getY(goals[i]) + 0.5;
         cz[i] = BlockPos.getZ(goals[i]) + 0.5;
      }
      BlockPos.MutableBlockPos goalPos = new BlockPos.MutableBlockPos();
      double eyeHeight = body.eyeHeight();
      double reach = body.reach() - 0.6;
      double reachSqr = reach * reach;
      double perBlock = this.fillerTicks + DESTROY_DELAY + 2.0;
      DigRoute route = this.digSearcher.find(this.grid, this.routeStart(body), this.fillerTicks, (x, y, z, g) -> {
         double ex = x + 0.5;
         double ey = y + eyeHeight;
         double ez = z + 0.5;
         double best = Double.NaN;
         Vec3 eye = null;
         for (int i = 0; i < n; i++) {
            double dx = ex - cx[i];
            double dy = ey - cy[i];
            double dz = ez - cz[i];
            if (dx * dx + dy * dy + dz * dz > reachSqr) {
               continue;
            }
            if (eye == null) {
               eye = new Vec3(ex, ey, ez);
            }
            if (cy[i] < y) {
               // Coal below the feet: the look at it must not go down through the ground the player stands on.
               double t = (ey - y) / (ey - cy[i]);
               if (Mth.floor(ex + t * (cx[i] - ex)) == x && Mth.floor(ez + t * (cz[i] - ez)) == z) {
                  continue;
               }
            }
            int blocks = this.grid.dig(eye, goalPos.set(goals[i]));
            if (blocks < 0) {
               continue;
            }
            double end = blocks * perBlock + this.coalTicks;
            double total = (g + end) * scales[i];
            if (!(total >= best)) {
               best = total;
               this.digChosen = i;
               this.digChosenEnd = end;
            }
         }
         return best;
      }, () -> this.digChosen, () -> this.digChosenEnd, DIG_SEARCH_BUDGET);
      this.events.digRouteSearched(this.digSearcher.popped);
      return route;
   }

   /**
    * The target for the next part of {@code route} (see {@link #digExact}), with its estimate.
    * Null when the player is off the route, a block on it can no longer be dug, or the player is at
    * its end and still cannot work on the coal.
    */
   private Target digStep(MineWorld world, MineBody body, DigRoute route, long goal, double scale) {
      if (this.grid.code(BlockPos.getX(goal), BlockPos.getY(goal), BlockPos.getZ(goal)) != MineGrid.COAL) {
         return null;
      }
      long at = this.feetCell;
      int from = at == route.start ? 0 : -1;
      for (int i = 0; i < route.steps.size() && from < 0; i++) {
         DigRoute.Step step = route.steps.get(i);
         if (BlockPos.asLong(step.x(), step.y(), step.z()) == at) {
            from = i + 1;
         }
      }
      if (from < 0) {
         return null;
      }
      double perBlock = this.fillerTicks + DESTROY_DELAY + 2.0;
      // What is left: the walk, the blocks still in the way, the dig to the coal from the end.
      double ticks = route.endTicks;
      BlockPos block = null;
      MineEvents.Kind kind = null;
      List<Vec3> way = new ArrayList<>();
      LongArrayList cells = new LongArrayList();
      for (int i = from; i < route.steps.size(); i++) {
         DigRoute.Step step = route.steps.get(i);
         long before = i == 0 ? route.start : BlockPos.asLong(route.steps.get(i - 1).x(), route.steps.get(i - 1).y(), route.steps.get(i - 1).z());
         if (!DigRoute.ground(this.grid.code(step.x(), step.y() - 1, step.z()))) {
            // The ground there is gone, or is a hazard now (magma, a fluid): not that way.
            return null;
         }
         ticks += 1.0 / PathSteering.WALK + (step.y() != BlockPos.getY(before) ? 3.0 : 0.0);
         // The cells the body needs, as they are now (a block may have come back, or a fluid in, since the route was found).
         cells.clear();
         DigRoute.bodyCells(BlockPos.getX(before), BlockPos.getY(before), BlockPos.getZ(before), step.x(), step.y(), step.z(), cells);
         for (int k = 0; k < cells.size(); k++) {
            long cell = cells.getLong(k);
            byte code = this.grid.code(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell));
            if (code == MineGrid.OPEN) {
               continue;
            }
            if (code != MineGrid.FILLER && code != MineGrid.COAL || this.skipped.containsKey(cell)) {
               return null;
            }
            ticks += code == MineGrid.COAL ? this.coalTicks : perBlock;
            if (block == null) {
               block = BlockPos.of(cell);
               kind = code == MineGrid.COAL ? MineEvents.Kind.COAL : MineEvents.Kind.FILLER;
            }
         }
         if (block == null) {
            way.add(step.feet());
         }
      }
      if (block == null) {
         // Nothing left in the way: walk to the end and dig to the coal from there.
         Vec3 end = way.isEmpty() ? null : way.getLast();
         if (end == null) {
            return null;
         }
         BlockPos coal = BlockPos.of(goal);
         int blocks = this.grid.dig(end.add(0.0, body.eyeHeight(), 0.0), coal);
         if (blocks < 0) {
            return null;
         }
         block = blocks == 0 ? coal : BlockPos.of(this.grid.firstBlocker);
         kind = blocks == 0 ? MineEvents.Kind.COAL : MineEvents.Kind.BLOCKER;
         Candidate candidate = new Candidate(goal, kind, 0.0, 1.0, 0.0, ticks);
         Target target = new Target(block, coal, kind, candidate, ticks * scale, List.copyOf(way), goal);
         target.digRoute = route;
         return target;
      }
      Candidate candidate = new Candidate(block.asLong(), kind, 0.0, 1.0, 0.0, ticks);
      Target target = new Target(block, block, kind, candidate, ticks * scale, List.copyOf(way), goal);
      target.digRoute = route;
      return target;
   }

   /** Ticks for the rest of a dig of {@code blocks} filler blocks once the first is broken: the others, then the coal. */
   private double digAfter(int blocks) {
      return (blocks - 1) * (this.fillerTicks + DESTROY_DELAY + 2.0) + DESTROY_DELAY + 2.0 + this.coalTicks;
   }

   private void addCandidate(Vec3 eye, MineBody body, long block, MineEvents.Kind kind, double after, double value, double breakTicks, double extra) {
      int x = BlockPos.getX(block);
      int y = BlockPos.getY(block);
      int z = BlockPos.getZ(block);
      double dx = x + 0.5 - eye.x;
      double dy = y + 0.5 - eye.y;
      double dz = z + 0.5 - eye.z;
      double distanceSqr = dx * dx + dy * dy + dz * dz;
      double reach = body.reach();
      if (this.nearOnly && distanceSqr > sqr(reach + 0.9)) {
         return;
      }
      double ticks;
      if (distanceSqr <= sqr(reach - 0.3)) {
         ticks = Math.max(turnTicks(body, dx, dy, dz), this.delayLeft);
      } else {
         // As the crow flies, a little more for the way round; the turn is made on the way (when the walk is long enough).
         ticks = Math.max((Math.sqrt(distanceSqr) - (reach - 0.5)) / PathSteering.WALK * 1.1 + 5.0, turnTicks(body, dx, dy, dz));
      }
      ticks += breakTicks + after + extra;
      double scale = (kind != MineEvents.Kind.FILLER && block == this.lastGoal ? KEEP_GOAL : 1.0) / value;
      this.candidates.add(new Candidate(block, kind, after, value, extra, ticks * scale));
   }

   /** Checks candidates in order of their estimate, as long as one could still beat the best found. */
   private Target evaluate(MineWorld world, MineBody body, boolean routes) {
      if (this.candidates.isEmpty()) {
         return null;
      }
      this.digSearched = false;
      this.digFound = null;
      // A heap: only the few candidates looked at are put in order.
      PriorityQueue<Candidate> queue = new PriorityQueue<>(this.candidates);
      Target best = null;
      int checked = 0;
      while (!queue.isEmpty()) {
         Candidate candidate = queue.poll();
         if (best != null && candidate.score >= best.score || checked++ >= MAX_EXACT) {
            break;
         }
         Target exact = this.exact(world, body, candidate, routes);
         if (exact != null && (best == null || exact.score < best.score)) {
            best = exact;
         }
      }
      return best;
   }

   /**
    * The candidate as a target, with its real cost: worked on from here, or a route to a spot it can
    * be worked on from. Null when it cannot be done (now).
    */
   private Target exact(MineWorld world, MineBody body, Candidate candidate, boolean routes) {
      BlockPos key = BlockPos.of(candidate.key);
      BlockState state = world.blocks().getBlockState(key);
      boolean wanted = candidate.kind == MineEvents.Kind.FILLER ? CoalMinePlanner.isFiller(state) : CoalMinePlanner.isCoal(state);
      if (!wanted) {
         this.grid.markDirty(key);
         this.grid.remembered().remove(candidate.key);
         return null;
      }
      double scale = (candidate.kind != MineEvents.Kind.FILLER && candidate.key == this.lastGoal ? KEEP_GOAL : 1.0) / candidate.value;
      Vec3 feet = body.position();
      Vec3 eye = body.eyePosition();
      if (body.onGround() && this.workable(world, body, feet, eye, key, candidate.kind, ENTER_MARGIN)) {
         Vec3 to = this.standHit.getLocation().subtract(eye);
         double ticks = Math.max(turnTicks(body, to.x, to.y, to.z), this.delayLeft) + this.standTicks(world, body, candidate) + candidate.extra;
         return new Target(this.standBlock, key, this.standKind, candidate, ticks * scale, List.of());
      }
      if (!routes) {
         return null;
      }
      Miss miss = this.unreachable.get(candidate.key);
      if (miss != null) {
         if (world.gameTime() < miss.until && miss.from.distanceToSqr(feet) <= 9.0) {
            return null;
         }
         this.unreachable.remove(candidate.key);
      }
      if (candidate.kind == MineEvents.Kind.BLOCKER) {
         // Buried coal: walking and digging planned together on the grid, for all of it at once.
         return this.digBest(world, body);
      }
      Route route = this.routes.get(candidate.key);
      if (route == null || route.from.distanceToSqr(feet) > 0.36) {
         if (this.routesLeft <= 0) {
            this.deferred = true;
            return null;
         }
         this.routesLeft--;
         List<Vec3> way = this.route(world, body, key, candidate.kind,
            this.grid.remembered().contains(candidate.key) ? REMEMBERED_ROUTE_BUDGET : candidate.kind == MineEvents.Kind.BLOCKER ? DIG_ROUTE_BUDGET : ROUTE_BUDGET);
         if (way.isEmpty()) {
            this.unreachable.put(candidate.key, new Miss(feet, world.gameTime() + UNREACHABLE_TICKS));
            // Coal remembered from further away that no walk reaches is forgotten (so it is not
            // searched for again and again); it is seen again if the grid comes back over it.
            this.grid.remembered().remove(candidate.key);
            return null;
         }
         if (this.routes.size() > 64) {
            this.routes.clear();
         }
         route = new Route(way, feet, Corridor.of(way, key), this.standBlock.immutable(), this.standKind, this.standTicks(world, body, candidate));
         this.routes.put(candidate.key, route);
      }
      Vec3 to = Vec3.atCenterOf(route.block).subtract(eye);
      double ticks = Math.max(CoalMinePlanner.walkTicks(route.path, feet), turnTicks(body, to.x, to.y, to.z)) + route.workTicks + candidate.extra;
      return new Target(route.block, key, route.kind, candidate, ticks * scale, route.path);
   }

   /** Ticks to break the block found by the last {@link #workable}, and what comes after it. */
   private double standTicks(MineWorld world, MineBody body, Candidate candidate) {
      double first = ticksToBreak(body, world.blocks().getBlockState(this.standBlock), this.standBlock);
      return this.standKind == MineEvents.Kind.BLOCKER ? first + this.digAfter(this.standDig) : first;
   }

   /**
    * Whether the candidate can be worked on from a player standing at {@code feet}: for coal and
    * stone, the block is in sight and in reach; for buried coal, the coal is in reach and the line
    * of sight to it runs through stone and cobblestone only, the first of which is in sight and in
    * reach. Either way the block to break is not one the player stands on, and breaking it below
    * the feet leaves the player a way to walk off. Sets {@link #standBlock} (the block to break),
    * {@link #standHit} (where to aim) and {@link #standDig} (blocks to dig to buried coal).
    */
   private boolean workable(MineWorld world, MineBody body, Vec3 feet, Vec3 eye, BlockPos key, MineEvents.Kind kind, double margin) {
      double halfWidth = body.bbWidth() / 2.0F;
      double reach = body.reach();
      Vec3 center = Vec3.atCenterOf(key);
      if (kind != MineEvents.Kind.BLOCKER) {
         if (eye.distanceToSqr(center) <= sqr(reach + 0.9) && !CoalMinePlanner.supportsPlayer(feet, halfWidth, key) && this.keepsExit(feet, key)) {
            BlockHitResult hit = CoalMinePlanner.visibleHit(world, body, eye, key);
            if (hit != null && CoalMinePlanner.withinReach(body, eye, hit, margin)) {
               this.standBlock = key;
               this.standHit = hit;
               this.standDig = 0;
               this.standKind = kind;
               return true;
            }
         }
         if (kind == MineEvents.Kind.FILLER) {
            return false;
         }
         // Coal with an open side that cannot be seen from here (behind a ledge, through a
         // gap too low to stand in): dig to it like buried coal.
      }
      if (eye.distanceToSqr(center) > sqr(reach - margin - 0.2)) {
         return false;
      }
      int blocks = this.grid.dig(eye, key);
      if (blocks <= 0) {
         return false;
      }
      BlockPos first = BlockPos.of(this.grid.firstBlocker);
      if (this.skipped.containsKey(this.grid.firstBlocker) || CoalMinePlanner.supportsPlayer(feet, halfWidth, first) || !this.keepsExit(feet, first)) {
         return false;
      }
      // The look at the coal must meet that block first (the grid's line and the game's raycast agree for full blocks).
      BlockHitResult hit = world.blocks().clip(new ClipContext(eye, center, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, body.collision()));
      if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(first) || !CoalMinePlanner.withinReach(body, eye, hit, margin)) {
         return false;
      }
      this.standBlock = first;
      this.standHit = hit;
      this.standDig = blocks;
      this.standKind = MineEvents.Kind.BLOCKER;
      return true;
   }

   /**
    * Breaking {@code block} leaves the player standing at {@code feet} a way to walk off: blocks at
    * or above the feet only open the way; below them, at least one side must still have ground to
    * step onto (level, a step up or a step down) with room for the body. So the miner never digs
    * itself onto a pillar it cannot walk down from.
    */
   private boolean keepsExit(Vec3 feet, BlockPos block) {
      int fx = Mth.floor(feet.x);
      int fy = Mth.floor(feet.y + 1.0E-3);
      int fz = Mth.floor(feet.z);
      if (block.getY() >= fy || Math.abs(block.getX() - fx) > 1 || Math.abs(block.getZ() - fz) > 1) {
         return true;
      }
      for (int i = 0; i < 4; i++) {
         int x = fx + (i == 0 ? 1 : i == 1 ? -1 : 0);
         int z = fz + (i == 2 ? 1 : i == 3 ? -1 : 0);
         if (this.standable(x, fy, z, block) || this.standable(x, fy - 1, z, block) || this.standable(x, fy + 1, z, block)) {
            return true;
         }
      }
      return false;
   }

   /** Feet fit at (x, y, z) on solid ground, with {@code removed} taken as broken; no fluid or other hazard in or under the body. */
   private boolean standable(int x, int y, int z, BlockPos removed) {
      byte ground = this.cell(x, y - 1, z, removed);
      return ground != MineGrid.OPEN && ground != MineGrid.UNKNOWN && ground != MineGrid.UNLOADED && !MineGrid.hazard(ground)
         && this.cell(x, y, z, removed) == MineGrid.OPEN && this.cell(x, y + 1, z, removed) == MineGrid.OPEN;
   }

   private byte cell(int x, int y, int z, BlockPos removed) {
      return x == removed.getX() && y == removed.getY() && z == removed.getZ() ? MineGrid.OPEN : this.grid.code(x, y, z);
   }

   /** A route from where the player is to the nearest spot (by walking) the candidate can be worked on from. */
   private List<Vec3> route(MineWorld world, MineBody body, BlockPos key, MineEvents.Kind kind, int budget) {
      double eyeHeight = body.eyeHeight();
      Vec3 center = Vec3.atCenterOf(key);
      double radius = Math.min(24.0, center.subtract(body.position()).horizontalDistance() + ROUTE_SLACK);
      return WalkPath.toStand(world.ground(), this.routeStart(body), center, eyeHeight, body.reach() + 0.5,
         feet -> this.workable(world, body, feet, feet.add(0.0, eyeHeight, 0.0), key, kind, 0.35),
         budget, ROUTE_TESTS, radius);
   }

   /**
    * Where a route starts: the feet, or in the air (a jump, a drop) the spot below them the player
    * will land on, so a route planned mid-jump does not start on a block beside the player at the
    * height of the jump (one the player cannot climb onto from below).
    */
   private Vec3 routeStart(MineBody body) {
      Vec3 feet = body.position();
      if (body.onGround()) {
         return feet;
      }
      int x = Mth.floor(feet.x);
      int z = Mth.floor(feet.z);
      int top = Mth.floor(feet.y);
      for (int y = top; y >= top - 4; y--) {
         byte code = this.grid.code(x, y, z);
         if (code == MineGrid.UNKNOWN || code == MineGrid.UNLOADED) {
            break;
         }
         if (code != MineGrid.OPEN) {
            return y + 1 <= feet.y ? new Vec3(feet.x, y + 1, feet.z) : feet;
         }
      }
      return feet;
   }

   /** While walking: a target that can be mined from right here and is much quicker takes over. */
   private void lookForBetter(MineWorld world, MineBody body, MineActions actions) {
      if (!body.onGround() || this.path.isEmpty()) {
         return;
      }
      Target here = this.plan(world, body, false);
      if (here == null || here.key.equals(this.target.key)) {
         return;
      }
      double left = this.walkLeft(body) + this.target.candidate.after() + this.fillerTicks;
      if (here.score < SWITCH_SHARE * left / this.target.candidate.value()) {
         this.clearTarget(actions);
         this.setTarget(here);
      }
   }

   private double walkLeft(MineBody body) {
      if (this.path.isEmpty() || this.step >= this.path.size()) {
         return 0.0;
      }
      return CoalMinePlanner.walkTicks(this.path.subList(this.step, this.path.size()), body.position());
   }

   // ---------------------------------------------------------------- Working

   private void work(MineWorld world, MineBody body, MineActions actions) {
      Vec3 eye = body.eyePosition();
      BlockPos block = this.target.block;
      if (!this.breaking && !this.minable(world, body, eye, this.mining ? 0.0 : ENTER_MARGIN)) {
         this.mining = false;
         this.walk(world, body, actions);
         return;
      }
      if (!this.mining) {
         this.mining = true;
         this.attemptTicks = 0;
      }
      if (body.onGround()) {
         // Stop here rather than slide on (the spot was chosen to mine from).
         PathSteering.Drive stop = PathSteering.brake(body.velocity(), body.yaw());
         if (stop.walk()) {
            actions.steer(stop.input(), true, false);
         }
      }
      Vec3 point = this.seen != null ? this.seen.getLocation() : Vec3.atCenterOf(block);
      Vec3 to = point.subtract(eye);
      float wantYaw = (float)Math.toDegrees(Math.atan2(-to.x, to.z));
      float wantPitch = (float)-Math.toDegrees(Math.atan2(to.y, to.horizontalDistance()));
      float yawError = Mth.wrapDegrees(wantYaw - body.yaw());
      float yawTurn = turnStep(yawError);
      float pitch = Mth.approach(body.pitch(), wantPitch, 6.0F);
      actions.look(body.yaw() + yawTurn, pitch);
      boolean settled = Math.abs(yawError - yawTurn) <= SETTLE_DEGREES && Math.abs(wantPitch - pitch) <= SETTLE_DEGREES;

      BlockHitResult view = CoalMinePlanner.crosshair(world, body);
      boolean onTarget = view != null && view.getBlockPos().equals(block);
      if (onTarget) {
         this.missTicks = 0;
         if (this.breaking || settled || this.delayLeft > 0) {
            this.hit(world, body, actions, view);
            if (this.target == null) {
               return;
            }
         }
      } else {
         this.burn(actions, view);
         if (++this.missTicks > 40) {
            this.skip(world, actions, "aim missed");
            return;
         }
      }
      if (++this.attemptTicks > MAX_ATTEMPT_TICKS) {
         this.skip(world, actions, "took too long");
      }
   }

   /** Whether the target can be mined from where the player is: on the ground, not standing on it, in sight and in reach. */
   private boolean minable(MineWorld world, MineBody body, Vec3 eye, double margin) {
      if (!body.onGround()) {
         return false;
      }
      if (this.seenFrom != null && this.seenFrom.distanceToSqr(eye) <= 1.0E-6 && this.seenMargin == margin) {
         return this.seen != null;
      }
      this.seenFrom = eye;
      this.seenMargin = margin;
      this.seen = null;
      if (!this.workable(world, body, body.position(), eye, this.target.key, this.target.kind, margin)) {
         return false;
      }
      if (!this.standBlock.equals(this.target.block)) {
         // Digging toward buried coal, the line of sight now meets another block first: pick again.
         this.target.stale = true;
         return false;
      }
      this.seen = this.standHit;
      return true;
   }

   /** Hits the target the crosshair is on; when it breaks, the next target is picked at once. */
   private void hit(MineWorld world, MineBody body, MineActions actions, BlockHitResult view) {
      BlockPos block = this.target.block;
      boolean wasBreaking = this.breaking;
      boolean swung = actions.continueDestroy(block, view.getDirection());
      if (this.delayLeft > 0) {
         this.delayLeft--;
      }
      this.breaking = actions.destroying();
      if (swung) {
         actions.swing(block, view.getDirection());
      }
      BlockState after = world.blocks().getBlockState(block);
      if (!CoalMinePlanner.isMineable(after)) {
         // Broken (the game predicts it at once): the game now ignores the key for a few ticks.
         this.delayLeft = wasBreaking ? DESTROY_DELAY : 0;
         this.breaking = false;
         this.grid.set(block, MineGrid.classify(world.blocks(), block, after), this.onChange);
         if (this.rechecks.size() < 2 * MAX_RECHECKS * RECHECK_AFTER_BREAK.length) {
            for (int delay : RECHECK_AFTER_BREAK) {
               this.rechecks.add(block.asLong());
               this.rechecks.add(world.gameTime() + delay);
            }
         }
         this.clearTarget(actions);
         this.choose(world, body);
      }
   }

   /**
    * Holding the attack key while turning, as a player would: while the game still ignores it after
    * a break, a hit on the block under the crosshair only counts the delay down.
    */
   private void burn(MineActions actions, BlockHitResult view) {
      if (this.delayLeft <= 0 || this.breaking || view == null) {
         return;
      }
      actions.continueDestroy(view.getBlockPos(), view.getDirection());
      this.delayLeft--;
      if (actions.destroying()) {
         // The count was off: nothing is to be broken here.
         actions.stopDestroy();
         this.delayLeft = 0;
      }
   }

   private void burnDelay(MineWorld world, MineBody body, MineActions actions) {
      if (this.delayLeft > 0) {
         this.burn(actions, CoalMinePlanner.crosshair(world, body));
      }
   }

   // ---------------------------------------------------------------- Walking

   private void walk(MineWorld world, MineBody body, MineActions actions) {
      this.stopBreak(actions);
      Vec3 feet = body.position();
      if (this.pathDirty || this.path.isEmpty()) {
         if (!this.newRoute(world, body, actions, this.path.isEmpty() ? "no route" : "walking stalled")) {
            return;
         }
      }
      this.step = this.advance(feet, body.onGround());
      if (this.step >= this.path.size()) {
         // At the end of the route, yet the block cannot be worked on from here: step onto the
         // exact spot the route was planned to, settle, then plan again.
         Vec3 end = this.path.getLast();
         PathSteering.Drive drive = PathSteering.follow(this.path, this.path.size() - 1, feet, body.velocity(), body.yaw(), body.onGround());
         this.lookWhileWalking(body, actions, body.yaw());
         if (end.subtract(feet).horizontalDistanceSqr() > 0.01) {
            actions.steer(drive.input(), drive.walk(), drive.jump());
         }
         if (body.onGround() && ++this.endTicks > END_TICKS) {
            this.endTicks = 0;
            if (this.target.digRoute != null) {
               // The dig route's end, and the coal cannot be dug to from here after all: another route, or other coal.
               this.events.replanned();
               this.undiggable.put(this.target.goal, new Miss(feet, world.gameTime() + UNREACHABLE_TICKS));
               this.dig = null;
               this.clearTarget(actions);
               return;
            }
            this.newRoute(world, body, actions, "route ended out of reach");
         }
         this.burnDelay(world, body, actions);
         return;
      }
      this.endTicks = 0;
      Vec3 waypoint = this.path.get(this.step);
      double distance = waypoint.subtract(feet).horizontalDistance() + Math.abs(waypoint.y - feet.y);
      if (this.step != this.stallStep || distance < this.stallBest - 0.05) {
         this.stallStep = this.step;
         this.stallBest = distance;
         this.stallTicks = 0;
      } else if (++this.stallTicks >= STALL_TICKS) {
         // Something unreported may be in the way (a break the server undid): read those cells now.
         BlockPos at = BlockPos.containing(waypoint.x, waypoint.y + 1.0E-3, waypoint.z);
         this.grid.markDirty(at.below());
         this.grid.markDirty(at);
         this.grid.markDirty(at.above());
         this.grid.flush(world, this.onChange);
         this.newRoute(world, body, actions, "walking stalled");
         return;
      }
      PathSteering.Drive drive = PathSteering.follow(this.path, this.step, feet, body.velocity(), body.yaw(), body.onGround());
      this.lookWhileWalking(body, actions, drive.heading());
      actions.steer(drive.input(), drive.walk(), drive.jump() && this.headRoom(body));
      this.burnDelay(world, body, actions);
   }

   /**
    * {@link WalkPath#advance}, except that a step up the player has not climbed is not passed
    * (as WalkPath does when the player looks to be beside the stretch after it, which it can be
    * from below, on the wrong side of the step) until the player is at the waypoint after it.
    */
   private int advance(Vec3 feet, boolean onGround) {
      int next = WalkPath.advance(this.path, this.step, feet, onGround);
      for (int i = this.step; i < next && i < this.path.size() - 1; i++) {
         Vec3 point = this.path.get(i);
         if (point.y - feet.y > 0.55) {
            Vec3 after = this.path.get(i + 1);
            boolean there = Math.abs(after.y - feet.y) <= 0.55 && after.subtract(feet).horizontalDistanceSqr() <= 0.36;
            return there ? next : i;
         }
      }
      return next;
   }

   /** Room to jump: the cells two blocks above the feet are open over every column the body is in (else the head bumps the ceiling). */
   private boolean headRoom(MineBody body) {
      Vec3 feet = body.position();
      double half = body.bbWidth() / 2.0;
      int y = Mth.floor(feet.y + 1.0E-3) + 2;
      for (int x = Mth.floor(feet.x - half); x <= Mth.floor(feet.x + half - 1.0E-6); x++) {
         for (int z = Mth.floor(feet.z - half); z <= Mth.floor(feet.z + half - 1.0E-6); z++) {
            byte code = this.grid.code(x, y, z);
            if (code != MineGrid.OPEN && code != MineGrid.UNKNOWN) {
               return false;
            }
         }
      }
      return true;
   }

   /** Faces the way the walk goes, or the target once it is close (so the aim is ready on arrival). */
   private void lookWhileWalking(MineBody body, MineActions actions, float heading) {
      Vec3 to = Vec3.atCenterOf(this.target.block).subtract(body.eyePosition());
      float wantYaw = heading;
      float wantPitch = 0.0F;
      float deadband = WALK_DEADBAND;
      if (to.length() <= body.reach() + PRE_AIM_DISTANCE) {
         wantYaw = (float)Math.toDegrees(Math.atan2(-to.x, to.z));
         wantPitch = (float)-Math.toDegrees(Math.atan2(to.y, to.horizontalDistance()));
         deadband = 0.0F;
      }
      float error = Mth.wrapDegrees(wantYaw - body.yaw());
      float turn = Math.abs(error) <= deadband ? 0.0F : turnStep(error);
      actions.look(body.yaw() + turn, Mth.approach(body.pitch(), wantPitch, 6.0F));
   }

   /** Plans the walk again from where the player is; skips the target after too many tries. False when the target was given up. */
   private boolean newRoute(MineWorld world, MineBody body, MineActions actions, String reason) {
      boolean again = !this.path.isEmpty() || this.pathDirty;
      if (again) {
         if (++this.replans > MAX_REPLANS) {
            this.skip(world, actions, reason);
            return false;
         }
         this.events.replanned();
      }
      this.routes.remove(this.target.key.asLong());
      List<Vec3> way = this.route(world, body, this.target.key, this.target.kind,
         this.target.kind == MineEvents.Kind.BLOCKER ? DIG_ROUTE_BUDGET : ROUTE_BUDGET);
      this.path = way;
      this.step = 0;
      this.pathDirty = false;
      this.stallStep = -1;
      this.stallTicks = 0;
      if (way.isEmpty()) {
         this.unreachable.put(this.target.key.asLong(), new Miss(body.position(), world.gameTime() + UNREACHABLE_TICKS));
         this.skip(world, actions, again ? reason : "no route");
         return false;
      }
      this.target.block = this.standBlock.immutable();
      this.target.kind = this.standKind;
      this.seenMargin = -1.0;
      return true;
   }

   private void skip(MineWorld world, MineActions actions, String reason) {
      this.events.targetSkipped(this.target.block, reason);
      for (BlockPos pos : new BlockPos[]{this.target.block, this.target.key}) {
         // Each time a block is given up on, it is left alone longer (100 ticks, then 200, 400, 800).
         int times = this.skipCounts.addTo(pos.asLong(), 1);
         this.skipped.put(pos.asLong(), world.gameTime() + (SKIP_TICKS << Math.min(times, 3)));
      }
      this.clearTarget(actions);
   }

   private void clearTarget(MineActions actions) {
      this.stopBreak(actions);
      this.target = null;
      this.path = List.of();
      this.step = 0;
      this.mining = false;
      this.attemptTicks = 0;
      this.seenFrom = null;
      this.seen = null;
   }

   private boolean stillThere() {
      if (this.target.stale) {
         return false;
      }
      byte code = this.grid.code(this.target.block);
      if (code == MineGrid.UNKNOWN) {
         return true;
      }
      if (this.target.kind == MineEvents.Kind.COAL ? code != MineGrid.COAL : code != MineGrid.FILLER) {
         return false;
      }
      if (this.target.kind != MineEvents.Kind.BLOCKER) {
         return true;
      }
      // Digging toward coal that is no longer there (mined by someone else) is pointless.
      byte goal = this.grid.code(this.target.key);
      return goal == MineGrid.COAL || goal == MineGrid.UNKNOWN;
   }

   /** A block in the grid changed: drop what depended on it. */
   private void changed(int x, int y, int z, byte before, byte after) {
      this.seenFrom = null;
      if (this.wait > 1) {
         this.wait = 1;
      }
      boolean walkable = (before == MineGrid.OPEN) != (after == MineGrid.OPEN);
      if (!walkable) {
         return;
      }
      if (!this.routes.isEmpty()) {
         this.routes.values().removeIf(route -> route.corridor.contains(x, y, z));
      }
      if (!this.unreachable.isEmpty()) {
         this.unreachable.long2ObjectEntrySet().removeIf(e -> {
            long key = e.getLongKey();
            return Math.abs(BlockPos.getX(key) - x) <= 2 && Math.abs(BlockPos.getY(key) - y) <= 2 && Math.abs(BlockPos.getZ(key) - z) <= 2;
         });
      }
      if (this.target != null && !this.path.isEmpty() && !this.pathDirty && this.step < this.path.size()
         && Corridor.of(this.path.subList(Math.max(0, this.step - 1), this.path.size()), this.target.key).contains(x, y, z)) {
         this.pathDirty = true;
      }
   }

   // ---------------------------------------------------------------- Estimates

   static double ticksToBreak(MineBody body, BlockState state, BlockPos pos) {
      float progress = body.destroyProgress(state, pos);
      return progress <= 0.0F ? 1000.0 : Math.ceil(1.0 / progress);
   }

   /** About how many ticks turning to look along (dx, dy, dz) takes at the mod's turn rate. */
   private static double turnTicks(MineBody body, double dx, double dy, double dz) {
      float yaw = (float)Math.toDegrees(Math.atan2(-dx, dz));
      float pitch = (float)-Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
      double yawError = Math.abs(Mth.wrapDegrees(yaw - body.yaw()));
      double yawTicks = 0.0;
      if (yawError > SETTLE_DEGREES) {
         if (yawError > 40.0) {
            yawTicks += (yawError - 40.0) / 14.0;
            yawError = 40.0;
         }
         yawTicks += Math.log(yawError / SETTLE_DEGREES) / -Math.log(0.65);
      }
      return Math.max(yawTicks, Math.max(0.0, Math.abs(pitch - body.pitch()) - SETTLE_DEGREES) / 6.0);
   }

   private static double sqr(double v) {
      return v * v;
   }

   /** The same turn rate as AutoFishClient's: the rest of a small error, else 35% of it, at most 14 degrees. */
   static float turnStep(float error) {
      return Math.abs(error) <= 1.0F ? error : Mth.clamp(error * 0.35F, -14.0F, 14.0F);
   }

   // ---------------------------------------------------------------- Records

   /** A candidate: {@code key} is the coal (visible or buried) or the stone block; {@code extra} is a preference cost (depth). */
   private record Candidate(long key, MineEvents.Kind kind, double after, double value, double extra, double score) implements Comparable<Candidate> {
      @Override
      public int compareTo(Candidate other) {
         return Double.compare(this.score, other.score);
      }
   }

   private static final class Target {
      /** The block to break now (for buried coal, the first block in the way). */
      BlockPos block;
      /** The coal (or stone) this is for. */
      final BlockPos key;
      MineEvents.Kind kind;
      final long goal;
      /** Estimated ticks to finish, per coal (lower is better). */
      final double score;
      final List<Vec3> path;
      final Candidate candidate;
      /** The line of sight to buried coal now meets another block: pick again. */
      boolean stale;
      /** The dig route this is part of, if any. */
      DigRoute digRoute;

      Target(BlockPos block, BlockPos key, MineEvents.Kind kind, Candidate candidate, double score, List<Vec3> path) {
         this(block, key, kind, candidate, score, path, candidate.kind() == MineEvents.Kind.FILLER ? NO_GOAL : candidate.key());
      }

      Target(BlockPos block, BlockPos key, MineEvents.Kind kind, Candidate candidate, double score, List<Vec3> path, long goal) {
         this.block = block.immutable();
         this.key = key.immutable();
         this.kind = kind;
         this.goal = goal;
         this.score = score;
         this.path = path;
         this.candidate = candidate;
      }
   }

   /** A route found for a candidate: from where, the blocks it depends on, the block to break at its end and the ticks of work there. */
   private record Route(List<Vec3> path, Vec3 from, Corridor corridor, BlockPos block, MineEvents.Kind kind, double workTicks) {
   }

   private record Miss(Vec3 from, long until) {
   }

   /** The blocks a route's walk depends on: around and under its waypoints, and the target. */
   private record Corridor(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
      static Corridor of(List<Vec3> path, BlockPos target) {
         int minX = target.getX();
         int minY = target.getY();
         int minZ = target.getZ();
         int maxX = minX;
         int maxY = minY;
         int maxZ = minZ;
         for (Vec3 p : path) {
            minX = Math.min(minX, Mth.floor(p.x));
            minY = Math.min(minY, Mth.floor(p.y));
            minZ = Math.min(minZ, Mth.floor(p.z));
            maxX = Math.max(maxX, Mth.floor(p.x));
            maxY = Math.max(maxY, Mth.floor(p.y));
            maxZ = Math.max(maxZ, Mth.floor(p.z));
         }
         return new Corridor(minX - 1, minY - 2, minZ - 1, maxX + 1, maxY + 2, maxZ + 1);
      }

      boolean contains(int x, int y, int z) {
         return x >= this.minX && x <= this.maxX && y >= this.minY && y <= this.maxY && z >= this.minZ && z <= this.maxZ;
      }
   }
}
