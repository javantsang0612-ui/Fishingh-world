package io.github.worldautofish.mine;

import io.github.worldautofish.MineActions;
import io.github.worldautofish.MineBody;
import io.github.worldautofish.MineEvents;
import io.github.worldautofish.MineWorld;
import io.github.worldautofish.WalkPath;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ToolMaterial;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * A deterministic, tick-by-tick simulation of the F7 miner in a voxel mine, close enough to the
 * game to compare miners: same blocks, same raycasts, vanilla-like walking and vanilla block
 * breaking for one fixed pickaxe.
 *
 * <p><b>Tick order</b> (as in Minecraft.tick): server events (packets: teleports, refills, placed
 * blocks) first; then the player moves with the keys the miner set at the end of the previous
 * tick; then game time advances; then the miner runs (Fabric END_CLIENT_TICK), and its look and
 * block-breaking calls take effect at once, its keys on the next tick.
 *
 * <p><b>Walking</b> follows LocalPlayer/LivingEntity for a player on stone (friction 0.6): the move
 * vector is scaled by 0.98 and squared onto the unit square (LocalPlayer.modifyInput), accelerated
 * by 0.1 x 0.216 / 0.6^3 per tick on the ground (0.02 in the air) in the player's yaw
 * (moveRelative), moved with collision against block shapes (axis by axis in vanilla's order,
 * VoxelShape collide), then slowed by 0.6 x 0.91 on the ground (0.91 in the air), gravity 0.08 and
 * vertical drag 0.98. Tiny speeds snap to zero as in LivingEntity.aiStep. Jumps give 0.42 upward
 * with a 10-tick jump delay while the key is held. Steady walking is 0.2158 blocks a tick (4.32
 * blocks/s). Not modelled: step-up onto slabs (the mines are full blocks), sprinting (the miner
 * does not sprint), entity collisions, the world border, server corrections.
 *
 * <p><b>Turning</b>: the miner's look calls set the rotation as Entity.setYRot/setXRot do (pitch
 * clamped to +-90); any rate limit is the miner's own.
 *
 * <p><b>Breaking</b> follows MultiPlayerGameMode (client prediction): startDestroyBlock begins at
 * progress 0 on a new block; each continueDestroyBlock on the same block adds
 * BlockState.getDestroyProgress = toolSpeed / hardness / 30 (correct tool) or / 100, toolSpeed / 5
 * while not on the ground; at 1.0 the block turns to air and the next 5 continueDestroyBlock calls
 * only count down (destroyDelay); another block restarts at 0; stopDestroyBlock drops the progress.
 * The tool speed comes from the real item ({@link Pickaxe}); hardness from the real block states.
 * The server's own break check and latency are not modelled.
 */
public final class MineSim implements MineWorld, MineBody, MineActions {
   static final float WIDTH = 0.6F;
   static final float HEIGHT = 1.8F;
   static final float EYE_HEIGHT = 1.62F;
   static final double REACH = 4.5;

   /**
    * The one pickaxe used for every run. Item stacks need the game's data components, which are not
    * loaded offline, so the tool is described by its tier: the speed comes from the real
    * ToolMaterial (iron: 6.0), and it is the right tool for the mine's blocks (stone, cobblestone,
    * coal ore and deepslate coal ore are all mineable with a pickaxe and need at most a wooden one).
    * Any other block is broken by hand: speed 1, and / 100 when it needs a tool.
    */
   public record Pickaxe(String name, float tierSpeed, int efficiency) {
      public static Pickaxe iron() {
         return new Pickaxe("unenchanted iron pickaxe", ToolMaterial.IRON.speed(), 0);
      }

      /** Diamond with Efficiency V (speed 34): stone in 2 ticks, coal ore in 3. */
      public static Pickaxe diamondEfficiency5() {
         return new Pickaxe("diamond pickaxe, Efficiency V", ToolMaterial.DIAMOND.speed(), 5);
      }

      /** A tool that breaks stone, cobblestone and coal ore in one hit (speed 100; deepslate coal ore takes 2 ticks). */
      public static Pickaxe instant() {
         return new Pickaxe("instant-break pickaxe (speed 100)", 100.0F, 0);
      }

      public static Pickaxe byName(String name) {
         return switch (name) {
            case "iron" -> iron();
            case "diamond-eff5" -> diamondEfficiency5();
            case "instant" -> instant();
            default -> throw new IllegalArgumentException("No pickaxe " + name + " (iron, diamond-eff5, instant)");
         };
      }

      static boolean pickaxeBlock(BlockState state) {
         return state.is(Blocks.STONE) || state.is(Blocks.COBBLESTONE) || state.is(Blocks.COAL_ORE) || state.is(Blocks.DEEPSLATE_COAL_ORE);
      }

      /** Player.getDestroySpeed for this pickaxe (no effects, attributes at default). */
      float speed(BlockState state, boolean onGround) {
         float f = pickaxeBlock(state) ? this.tierSpeed : 1.0F;
         if (f > 1.0F && this.efficiency > 0) {
            f += this.efficiency * this.efficiency + 1;
         }
         if (!onGround) {
            f /= 5.0F;
         }
         return f;
      }

      /** BlockState.getDestroyProgress for this pickaxe. */
      float progress(BlockState state, BlockGetter level, BlockPos pos, boolean onGround) {
         float hardness = state.getDestroySpeed(level, pos);
         if (hardness == -1.0F) {
            return 0.0F;
         }
         int divisor = !state.requiresCorrectToolForDrops() || pickaxeBlock(state) ? 30 : 100;
         return this.speed(state, onGround) / hardness / divisor;
      }

      /** Ticks of continueDestroyBlock to break a block from progress 0, standing on the ground. */
      public int ticksToBreak(BlockState state) {
         float progress = 0.0F;
         float step = this.progress(state, SimWorld.emptyGetter(), BlockPos.ZERO, true);
         if (step <= 0.0F) {
            return Integer.MAX_VALUE;
         }
         int ticks = 0;
         while (progress < 1.0F) {
            progress += step;
            ticks++;
         }
         return ticks;
      }
   }

   /** Something the server does: checked at the start of every tick until it returns true. */
   public interface SimEvent {
      boolean fire(MineSim sim);
   }

   public final Scenario scenario;
   public final SimWorld world;
   public final Miner miner;
   public final Pickaxe pickaxe;
   /** What a mine reset puts back. */
   private final BlockState[] original;
   private final List<SimEvent> events;

   // Player.
   Vec3 pos;
   Vec3 vel = Vec3.ZERO;
   float yaw;
   float pitch;
   boolean onGround;
   private int noJumpDelay;
   /** AutoFishClient.lastPosition: where the player was at the end of the previous tick. */
   private Vec3 lastPosition;
   // Keys for the next tick (AutoFishClient's walkingInput, walk, jump).
   private Vec2 moveInput = Vec2.ZERO;
   private boolean walkKey;
   private boolean jumpKey;
   // MultiPlayerGameMode.
   private BlockPos destroyPos;
   private boolean destroying;
   private float destroyProgress;
   private int destroyDelay;
   // Bookkeeping.
   long gameTime;
   int tick;
   boolean stopped;
   String stopReason;
   /** Set by the blocked-path scenario: the tick its door was closed (0 while open). */
   public int doorClosedTick;
   /** For server events: the last block broken, what it was, and the tick (-1 for none). */
   public BlockPos lastBroken;
   public BlockState lastBrokenState;
   public int lastBrokenTick = -1;
   private boolean progressedThisTick;
   /** A block broke in one hit this tick (no destroy progress is left to see). */
   private boolean brokeInstantly;
   /** The attack key only counted the game's destroy delay down this tick (measurement only). */
   boolean delayBurnedThisTick;
   private boolean walkedLastTick;
   private boolean mining = true;
   /** Stuck detection: positions over the last two seconds, the last tick with break progress, the current episode. */
   static final int STUCK_WINDOW = 40;
   private final Vec3[] history = new Vec3[STUCK_WINDOW];
   private int lastProgressTick = -1;
   private boolean stuck;
   private Vec3 stuckAnchor;
   public final Metrics metrics;

   public MineSim(Scenario scenario, Miner miner, Pickaxe pickaxe) {
      this.scenario = scenario;
      Scenario.Layout layout = scenario.build();
      this.world = layout.world();
      this.original = layout.refill() != null ? layout.refill() : this.world.snapshot();
      this.events = new ArrayList<>(layout.events());
      this.miner = miner;
      this.pickaxe = pickaxe;
      this.pos = layout.spawn();
      this.yaw = layout.yaw();
      this.lastPosition = this.pos;
      this.onGround = this.world.collides(this.box().move(0.0, -0.01, 0.0));
      // Standing still on the ground, a player's vertical speed at the start of a tick is one tick of gravity.
      this.vel = this.onGround ? new Vec3(0.0, -0.08 * 0.98F, 0.0) : Vec3.ZERO;
      this.metrics = new Metrics(scenario.name(), miner.name(), scenario.ticks());
      this.world.listen((p, state) -> this.miner.blockChanged(p, state));
      this.miner.setEvents(this.metrics);
   }

   /** Runs the scenario: F7 pressed at tick 0, then {@link Scenario#ticks()} ticks. */
   public Metrics run() {
      this.miner.start();
      for (this.tick = 0; this.tick < this.scenario.ticks(); this.tick++) {
         this.step();
      }
      this.metrics.finish(this);
      return this.metrics;
   }

   /** One game tick. */
   void step() {
      this.events.removeIf(e -> e.fire(this));
      Vec3 before = this.pos;
      boolean walkingInput = this.walkKey;
      this.physics();
      this.gameTime++;
      this.lastPosition = this.pos;
      // AutoFishClient.tick clears the keys, then the miner sets them again.
      this.walkKey = false;
      this.jumpKey = false;
      this.progressedThisTick = false;
      this.brokeInstantly = false;
      this.delayBurnedThisTick = false;
      long nanos = 0L;
      if (this.mining) {
         long start = System.nanoTime();
         this.miner.tick(this, this, this);
         nanos = System.nanoTime() - start;
      }
      Vec3 moved = this.pos.subtract(before);
      double horizontal = moved.horizontalDistance();
      this.walkedLastTick = walkingInput && horizontal > 0.02;
      // Busy: moving along (jumping or bobbing in place does not count) or making break progress.
      boolean active = horizontal >= 0.02 || this.progressedThisTick;
      if (this.progressedThisTick) {
         this.lastProgressTick = this.tick;
      }
      this.history[this.tick % STUCK_WINDOW] = this.pos;
      if (this.stuck) {
         this.metrics.stuckTicks++;
         if (this.progressedThisTick || this.pos.subtract(this.stuckAnchor).horizontalDistance() > 1.0) {
            this.stuck = false;
         }
      } else if (walkingInput && this.tick >= STUCK_WINDOW && this.lastProgressTick < this.tick - STUCK_WINDOW
         && this.pos.subtract(this.history[(this.tick + 1) % STUCK_WINDOW]).horizontalDistance() < 0.5) {
         // Walking keys held, yet under half a block covered and nothing broken in two seconds.
         this.stuck = true;
         this.stuckAnchor = this.pos;
         this.metrics.stuckEpisodes++;
         this.metrics.stuckTicks++;
      }
      this.metrics.tick(this, nanos, active, walkingInput);
   }

   // ---------------------------------------------------------------- Server events

   /** The player is walking (keys held and moving). */
   public boolean walking() {
      return this.walkedLastTick;
   }

   /** A block is being broken with some progress made (or, with a pickaxe that breaks it in one hit, was broken last tick). */
   public boolean breakingNow() {
      return this.destroying && this.destroyProgress > 0.0F || this.brokeInstantly;
   }

   public Vec3 position() {
      return this.pos;
   }

   /** In a stuck episode (see the stuck detection in {@link #step}): for logs. */
   public boolean stuckNow() {
      return this.stuck;
   }

   public int tickNumber() {
      return this.tick;
   }

   /**
    * Puts the player at {@code to} the way the client does itself (Entity.absSnapTo, as
    * ClientLevel.syncBlockState does when a block the server put back would hold the player): no
    * server teleport, the speed is kept.
    */
   public void snapTo(Vec3 to) {
      this.pos = to;
   }

   /** The server places or removes a block. */
   public void serverSet(BlockPos p, BlockState state) {
      this.world.set(p, state);
   }

   /**
    * A server teleport, handled as AutoFishClient.afterServerPosition does while mining: up by
    * two or more blocks resets the miner (the 1.14.3 mine reset); otherwise a move of four
    * blocks or more stops mining.
    */
   public void serverTeleport(Vec3 to) {
      double rise = to.y - this.lastPosition.y;
      double distanceSqr = to.distanceToSqr(this.lastPosition);
      this.pos = to;
      this.vel = Vec3.ZERO;
      if (!this.mining) {
         return;
      }
      if (rise >= 2.0) {
         this.miner.teleportedUp(this);
         this.walkKey = false;
         this.jumpKey = false;
         this.metrics.resetTicks.add(this.tick);
      } else if (distanceSqr >= 16.0) {
         this.mining = false;
         this.stopped = true;
         this.stopReason = "Mining stopped after the server moved you.";
         this.miner.stopBreak(this);
         this.walkKey = false;
         this.jumpKey = false;
      } else {
         return;
      }
      this.lastPosition = to;
   }

   /** The server resets the mine: the blocks are refilled (the scenario's refill, else as at the start), then the player is teleported to {@code to}. */
   public void resetMine(Vec3 to) {
      this.world.restore(this.original);
      this.serverTeleport(to);
      this.metrics.clearedByReset.add(this.miner.targetBlock() == null && this.miner.path().isEmpty() && this.miner.skippedCount() == 0);
   }

   // ---------------------------------------------------------------- Player movement

   AABB box() {
      double half = WIDTH / 2.0;
      return new AABB(this.pos.x - half, this.pos.y, this.pos.z - half, this.pos.x + half, this.pos.y + HEIGHT, this.pos.z + half);
   }

   private void physics() {
      float xxa = 0.0F;
      float zza = 0.0F;
      boolean jumping = false;
      if (this.walkKey) {
         Vec2 input = modifyInput(this.moveInput);
         xxa = input.x;
         zza = input.y;
         jumping = this.jumpKey;
      }
      if (this.noJumpDelay > 0) {
         this.noJumpDelay--;
      }
      double vx = this.vel.x;
      double vy = this.vel.y;
      double vz = this.vel.z;
      if (vx * vx + vz * vz < 9.0E-6) {
         vx = 0.0;
         vz = 0.0;
      }
      if (Math.abs(vy) < 0.003) {
         vy = 0.0;
      }
      this.vel = new Vec3(vx, vy, vz);
      if (jumping) {
         if (this.onGround && this.noJumpDelay == 0) {
            this.vel = new Vec3(this.vel.x, Math.max(0.42F, this.vel.y), this.vel.z);
            this.noJumpDelay = 10;
         }
      } else {
         this.noJumpDelay = 0;
      }
      float friction = this.onGround ? 0.6F : 1.0F;
      float slowdown = friction * 0.91F;
      float speed = this.onGround ? 0.1F * (0.21600002F / (friction * friction * friction)) : 0.02F;
      this.moveRelative(speed, xxa, zza);
      this.move(this.vel);
      double y = this.vel.y - 0.08;
      this.vel = new Vec3(this.vel.x * slowdown, y * 0.98F, this.vel.z * slowdown);
   }

   /** LocalPlayer.modifyInput without item use or sneaking. */
   static Vec2 modifyInput(Vec2 input) {
      if (input.lengthSquared() == 0.0F) {
         return input;
      }
      Vec2 scaled = input.scale(0.98F);
      float length = scaled.length();
      if (length <= 0.0F) {
         return scaled;
      }
      Vec2 unit = scaled.scale(1.0F / length);
      float ax = Math.abs(unit.x);
      float ay = Math.abs(unit.y);
      float ratio = ay > ax ? ax / ay : ay / ax;
      float toSquare = Mth.sqrt(1.0F + ratio * ratio);
      return unit.scale(Math.min(length * toSquare, 1.0F));
   }

   private void moveRelative(float speed, float xxa, float zza) {
      Vec3 input = new Vec3(xxa, 0.0, zza);
      double lengthSqr = input.lengthSqr();
      if (lengthSqr < 1.0E-7) {
         return;
      }
      Vec3 v = (lengthSqr > 1.0 ? input.normalize() : input).scale(speed);
      float sin = Mth.sin(this.yaw * (float)(Math.PI / 180.0));
      float cos = Mth.cos(this.yaw * (float)(Math.PI / 180.0));
      this.vel = this.vel.add(v.x * cos - v.z * sin, v.y, v.z * cos + v.x * sin);
   }

   private void move(Vec3 movement) {
      AABB box = this.box();
      List<VoxelShape> shapes = this.world.shapesAround(box.expandTowards(movement));
      Vec3 done = Vec3.ZERO;
      for (Axis axis : Direction.axisStepOrder(movement)) {
         double wanted = movement.get(axis);
         if (wanted != 0.0) {
            double allowed = Shapes.collide(axis, box.move(done), shapes, wanted);
            done = done.with(axis, allowed);
         }
      }
      this.pos = this.pos.add(done);
      boolean hitX = !Mth.equal(movement.x, done.x);
      boolean hitZ = !Mth.equal(movement.z, done.z);
      boolean hitY = movement.y != done.y;
      this.onGround = hitY && movement.y < 0.0;
      if (hitX || hitZ) {
         this.vel = new Vec3(hitX ? 0.0 : this.vel.x, this.vel.y, hitZ ? 0.0 : this.vel.z);
      }
      if (hitY) {
         this.vel = new Vec3(this.vel.x, 0.0, this.vel.z);
      }
   }

   // ---------------------------------------------------------------- MineWorld

   @Override
   public BlockGetter blocks() {
      return this.world;
   }

   @Override
   public boolean hasChunk(int chunkX, int chunkZ) {
      return true;
   }

   @Override
   public long gameTime() {
      return this.gameTime;
   }

   @Override
   public WalkPath.Ground ground() {
      this.metrics.routeSearches++;
      return this.world;
   }

   // ---------------------------------------------------------------- MineBody

   @Override
   public Vec3 eyePosition() {
      return new Vec3(this.pos.x, this.pos.y + EYE_HEIGHT, this.pos.z);
   }

   @Override
   public float eyeHeight() {
      return EYE_HEIGHT;
   }

   @Override
   public float bbWidth() {
      return WIDTH;
   }

   @Override
   public boolean onGround() {
      return this.onGround;
   }

   @Override
   public double reach() {
      return REACH;
   }

   @Override
   public float yaw() {
      return this.yaw;
   }

   @Override
   public float pitch() {
      return this.pitch;
   }

   @Override
   public Vec3 velocity() {
      return this.vel;
   }

   /** Entity.calculateViewVector. */
   @Override
   public Vec3 viewVector() {
      float x = this.pitch * (float)(Math.PI / 180.0);
      float y = -this.yaw * (float)(Math.PI / 180.0);
      float cosY = Mth.cos(y);
      float sinY = Mth.sin(y);
      float cosX = Mth.cos(x);
      float sinX = Mth.sin(x);
      return new Vec3(sinY * cosX, -sinX, cosY * cosX);
   }

   @Override
   public CollisionContext collision() {
      return CollisionContext.empty();
   }

   /** The pickaxe's BlockState.getDestroyProgress standing on the ground (what the game's adapter reports). */
   @Override
   public float destroyProgress(BlockState state, BlockPos p) {
      return this.pickaxe.progress(state, this.world, p, true);
   }

   // ---------------------------------------------------------------- MineActions

   @Override
   public void steer(Vec2 input, boolean walk, boolean jump) {
      this.moveInput = input;
      this.walkKey = walk;
      this.jumpKey = jump;
   }

   /** Entity.setYRot / setXRot. */
   @Override
   public void look(float newYaw, float newPitch) {
      if (Float.isFinite(newYaw)) {
         this.yaw = newYaw;
      }
      if (Float.isFinite(newPitch)) {
         this.pitch = Math.clamp(newPitch % 360.0F, -90.0F, 90.0F);
      }
   }

   @Override
   public boolean startDestroy(BlockPos p, Direction face) {
      if (!this.destroying || !p.equals(this.destroyPos)) {
         BlockState state = this.world.get(p.getX(), p.getY(), p.getZ());
         if (!state.isAir() && this.pickaxe.progress(state, this.world, p, this.onGround) >= 1.0F) {
            // Broken in one hit: work done this tick, as a tick of progress is.
            this.progressedThisTick = true;
            this.brokeInstantly = true;
            this.destroyBlock(p, state);
         } else {
            this.destroying = true;
            this.destroyPos = p.immutable();
            this.destroyProgress = 0.0F;
         }
      }
      return true;
   }

   @Override
   public boolean continueDestroy(BlockPos p, Direction face) {
      if (this.destroyDelay > 0) {
         this.destroyDelay--;
         this.delayBurnedThisTick = true;
         return true;
      }
      if (!this.destroying || !p.equals(this.destroyPos)) {
         return this.startDestroy(p, face);
      }
      BlockState state = this.world.get(p.getX(), p.getY(), p.getZ());
      if (state.isAir()) {
         this.destroying = false;
         return false;
      }
      this.destroyProgress += this.pickaxe.progress(state, this.world, p, this.onGround);
      this.progressedThisTick = true;
      if (this.destroyProgress >= 1.0F) {
         this.destroying = false;
         this.destroyBlock(p, state);
         this.destroyProgress = 0.0F;
         this.destroyDelay = 5;
      }
      return true;
   }

   @Override
   public boolean destroying() {
      return this.destroying;
   }

   @Override
   public void stopDestroy() {
      if (this.destroying) {
         this.destroying = false;
         this.destroyProgress = 0.0F;
      }
   }

   @Override
   public void swing(BlockPos p, Direction face) {
      this.metrics.swings++;
   }

   private void destroyBlock(BlockPos p, BlockState state) {
      this.lastBroken = p.immutable();
      this.lastBrokenState = state;
      this.lastBrokenTick = this.tick;
      this.world.set(p, Blocks.AIR.defaultBlockState());
      this.metrics.broke(this, state);
   }

   // ---------------------------------------------------------------- Metrics

   /** What a run measured. Also the miner's {@link MineEvents} listener. */
   public static final class Metrics implements MineEvents {
      public final String scenario;
      public final String miner;
      public final int ticks;
      public int coal;
      public int filler;
      public int otherBroken;
      public int firstCoalTick = -1;
      /** The tick (1-based) the last block of any kind broke, -1 for none. */
      public int lastBreakTick = -1;
      public int idleTicks;
      /** Idle ticks split by whether the miner had a target at the end of the tick. */
      public int idleWithTarget;
      public int idleWithoutTarget;
      public int walkTicks;
      public int stuckEpisodes;
      public int stuckTicks;
      public int replans;
      public int routeSearches;
      /** Dig route searches (the current miner's grid search for buried coal) and the spots they looked at. */
      public int digSearches;
      public long digSpots;
      /** Smoothness: yaw turns that reverse direction (each at least half a degree) while the walk keys are held. */
      public int yawReversals;
      /** Routes the player moved along, the extra starts on them (stops of two ticks or more part way), and how far the player went past their ends. */
      public int pathsWalked;
      public int extraStarts;
      public double overshootSum;
      public double overshootMax;
      /**
       * Standing around between blocks: ticks on the ground with no movement, no break progress and
       * no destroy-delay count-down, from a block broken until the player next moves or makes
       * break progress (summed, and the longest such wait); {@link #pausesAfterBreaks} over the
       * blocks broken.
       */
      public int pauseTicks;
      public int pauseMax;
      /** Route-search and sight work per tick (ground checks + dig-route spots + raycasts, deterministic): the most in one tick, and which tick. */
      public long workMax;
      public int workMaxTick;
      public long surfaceCalls;
      public long clearCalls;
      public long blockReads;
      public long raycasts;
      public int targets;
      public final int[] targetsByKind = new int[MineEvents.Kind.values().length];
      public int noTargetSearches;
      public final TreeMap<String, Integer> skips = new TreeMap<>();
      public int targetsGone;
      public int swings;
      public final List<Integer> resetTicks = new ArrayList<>();
      /** The tick (1-based) each coal block broke, and each block of any kind. */
      public final List<Integer> coalTicks = new ArrayList<>();
      public final List<Integer> breakTicks = new ArrayList<>();
      /** Right after each mine reset: whether the miner had no target, no route and no skipped blocks. */
      public final List<Boolean> clearedByReset = new ArrayList<>();
      /** Ticks from each reset to the next target chosen, and to the next block broken (-1 when none). */
      public final List<Integer> resumeToTarget = new ArrayList<>();
      public final List<Integer> resumeToBreak = new ArrayList<>();
      public final long[] nanos;
      public boolean stopped;
      public String stopReason;
      private long hash = 0xcbf29ce484222325L;
      private int currentTick;
      private int pendingTarget = -1;
      private int pendingBreak = -1;
      private final List<String> log = new ArrayList<>();
      private float lastYaw = Float.NaN;
      private int lastYawSign;
      private Vec3 lastPos;
      private int stillTicks;
      private List<Vec3> currentPath = List.of();
      private int startsOnPath;
      private Vec3 pathEnd;
      private Vec3 pathDirection;
      private double pathOvershoot;
      private boolean afterBreak;
      private int pause;
      private long workBefore;

      Metrics(String scenario, String miner, int ticks) {
         this.scenario = scenario;
         this.miner = miner;
         this.ticks = ticks;
         this.nanos = new long[ticks];
      }

      void tick(MineSim sim, long ns, boolean active, boolean walking) {
         this.currentTick = sim.tick + 1;
         this.nanos[sim.tick] = ns;
         if (walking) {
            this.walkTicks++;
         }
         if (!active) {
            this.idleTicks++;
            if (sim.miner.targetBlock() != null) {
               this.idleWithTarget++;
            } else {
               this.idleWithoutTarget++;
            }
         }
         this.mix(Double.doubleToLongBits(sim.pos.x));
         this.mix(Double.doubleToLongBits(sim.pos.y));
         this.mix(Double.doubleToLongBits(sim.pos.z));
         this.mix(Float.floatToIntBits(sim.yaw));
         this.mix(Float.floatToIntBits(sim.pitch));
         this.mix(Float.floatToIntBits(sim.destroyProgress));
         BlockPos target = sim.miner.targetBlock();
         this.mix(target == null ? -1L : target.asLong());
         this.smoothness(sim, walking);
         // Measurement only (not in the trace).
         if (active) {
            // (The tick of the break itself made progress too: the wait starts after it.)
            if (this.lastBreakTick != this.currentTick) {
               this.afterBreak = false;
            }
         } else if (this.afterBreak && sim.onGround && !sim.delayBurnedThisTick) {
            this.pauseTicks++;
            this.pause++;
            this.pauseMax = Math.max(this.pauseMax, this.pause);
         }
         long work = sim.world.surfaceCalls + sim.world.clearCalls + sim.world.raycasts + this.digSpots;
         if (work - this.workBefore > this.workMax) {
            this.workMax = work - this.workBefore;
            this.workMaxTick = this.currentTick;
         }
         this.workBefore = work;
      }

      /** Mean ticks standing around after each block broken (see {@link #pauseTicks}). */
      public double pausesAfterBreaks() {
         int broken = this.coal + this.filler + this.otherBroken;
         return broken == 0 ? 0.0 : (double)this.pauseTicks / broken;
      }

      /** Measures only: yaw reversals while walking, stops part way along a route, and overshoot past a route's end. */
      private void smoothness(MineSim sim, boolean walking) {
         float yaw = sim.yaw;
         if (walking && !Float.isNaN(this.lastYaw)) {
            float turn = net.minecraft.util.Mth.wrapDegrees(yaw - this.lastYaw);
            if (Math.abs(turn) >= 0.5F) {
               int sign = turn > 0.0F ? 1 : -1;
               if (this.lastYawSign != 0 && sign != this.lastYawSign) {
                  this.yawReversals++;
               }
               this.lastYawSign = sign;
            }
         } else if (!walking) {
            this.lastYawSign = 0;
         }
         this.lastYaw = yaw;
         double step = this.lastPos == null ? 0.0 : sim.pos.subtract(this.lastPos).horizontalDistance();
         boolean moved = step >= 0.02;
         this.lastPos = sim.pos;
         List<Vec3> path = sim.miner.path();
         if (path != this.currentPath) {
            this.finishPath();
            this.currentPath = path;
            this.startsOnPath = 0;
            this.pathOvershoot = 0.0;
            this.pathEnd = null;
            this.pathDirection = null;
            if (!path.isEmpty()) {
               this.pathEnd = path.getLast();
               Vec3 before = path.size() > 1 ? path.get(path.size() - 2) : sim.pos;
               Vec3 direction = new Vec3(this.pathEnd.x - before.x, 0.0, this.pathEnd.z - before.z);
               this.pathDirection = direction.lengthSqr() > 1.0E-6 ? direction.normalize() : null;
            }
         }
         if (!path.isEmpty()) {
            // A stop is two ticks or more standing still on the ground (under 0.01 blocks a tick):
            // a single slow tick, a slow drift while dropping down or bumping a step while jumping
            // it, is not.
            if (moved && (this.startsOnPath == 0 || this.stillTicks >= 2)) {
               this.startsOnPath++;
               if (this.startsOnPath > 1 && this.log.size() < 4000) {
                  this.log.add(this.currentTick + " walk restarted part way along the route");
               }
            }
            if (this.pathDirection != null) {
               Vec3 offset = new Vec3(sim.pos.x - this.pathEnd.x, 0.0, sim.pos.z - this.pathEnd.z);
               // Near the end and on its level (a route may pass above or below its own end first).
               if (offset.length() <= 1.5 && Math.abs(sim.pos.y - this.pathEnd.y) <= 0.6) {
                  this.pathOvershoot = Math.max(this.pathOvershoot, offset.dot(this.pathDirection));
               }
            }
         }
         this.stillTicks = sim.onGround && step < 0.01 ? this.stillTicks + 1 : moved ? 0 : this.stillTicks;
      }

      private void finishPath() {
         if (this.currentPath.isEmpty() || this.startsOnPath == 0) {
            return;
         }
         this.pathsWalked++;
         this.extraStarts += this.startsOnPath - 1;
         this.overshootSum += this.pathOvershoot;
         this.overshootMax = Math.max(this.overshootMax, this.pathOvershoot);
         if (this.pathOvershoot > 0.5 && this.log.size() < 4000) {
            this.log.add(this.currentTick + String.format(java.util.Locale.ROOT, " walked %.2f blocks past the route's end %s", this.pathOvershoot, this.pathEnd));
         }
      }

      /** Yaw reversals per minute of walking (keys held). */
      public double yawReversalsPerWalkMinute() {
         return this.walkTicks == 0 ? 0.0 : this.yawReversals / (this.walkTicks / 1200.0);
      }

      /** Stops part way (a start after the first) per route walked. */
      public double stopsPerPath() {
         return this.pathsWalked == 0 ? 0.0 : (double)this.extraStarts / this.pathsWalked;
      }

      /** Mean distance past a route's end (blocks). */
      public double overshootMean() {
         return this.pathsWalked == 0 ? 0.0 : this.overshootSum / this.pathsWalked;
      }

      public double fillerPerMinute() {
         return this.filler / this.minutes();
      }

      private void mix(long value) {
         this.hash ^= value;
         this.hash *= 0x100000001b3L;
      }

      void broke(MineSim sim, BlockState state) {
         this.lastBreakTick = sim.tick + 1;
         this.breakTicks.add(sim.tick + 1);
         this.afterBreak = true;
         this.pause = 0;
         if (state.is(Blocks.COAL_ORE) || state.is(Blocks.DEEPSLATE_COAL_ORE)) {
            this.coal++;
            this.coalTicks.add(sim.tick + 1);
            if (this.firstCoalTick < 0) {
               this.firstCoalTick = sim.tick + 1;
            }
         } else if (state.is(Blocks.STONE) || state.is(Blocks.COBBLESTONE)) {
            this.filler++;
         } else {
            this.otherBroken++;
         }
         if (this.pendingBreak >= 0) {
            this.resumeToBreak.set(this.resumeToBreak.size() - 1, sim.tick + 1 - this.pendingBreak);
            this.pendingBreak = -1;
         }
      }

      void finish(MineSim sim) {
         this.finishPath();
         this.currentPath = List.of();
         this.stopped = sim.stopped;
         this.stopReason = sim.stopReason;
         this.surfaceCalls = sim.world.surfaceCalls;
         this.clearCalls = sim.world.clearCalls;
         this.blockReads = sim.world.blockReads;
         this.raycasts = sim.world.raycasts;
      }

      /** A hash of the whole run (position, rotation, break progress and target every tick): equal runs, equal hashes. */
      public long trace() {
         return this.hash;
      }

      public double minutes() {
         return this.ticks / 20.0 / 60.0;
      }

      public double coalPerMinute() {
         return this.coal / this.minutes();
      }

      public double blocksPerMinute() {
         return (this.coal + this.filler + this.otherBroken) / this.minutes();
      }

      public double idlePercent() {
         return 100.0 * this.idleTicks / this.ticks;
      }

      /** Seconds to the first coal broken, or NaN. */
      public double firstCoalSeconds() {
         return this.firstCoalTick < 0 ? Double.NaN : this.firstCoalTick / 20.0;
      }

      public int skipCount() {
         return this.skips.values().stream().mapToInt(Integer::intValue).sum();
      }

      public double nanosMean() {
         double sum = 0.0;
         for (long n : this.nanos) {
            sum += n;
         }
         return sum / this.nanos.length;
      }

      public long nanosPercentile(double p) {
         long[] sorted = this.nanos.clone();
         java.util.Arrays.sort(sorted);
         return sorted[Math.min(sorted.length - 1, (int)Math.ceil(p / 100.0 * sorted.length) - 1)];
      }

      public int ticksOver(long limit) {
         int n = 0;
         for (long ns : this.nanos) {
            if (ns > limit) {
               n++;
            }
         }
         return n;
      }

      public long nanosMax() {
         long max = 0L;
         for (long n : this.nanos) {
            max = Math.max(max, n);
         }
         return max;
      }

      public List<String> log() {
         return this.log;
      }

      // MineEvents.

      @Override
      public void targetChosen(BlockPos block, MineEvents.Kind kind, int pathPoints) {
         this.targets++;
         this.targetsByKind[kind.ordinal()]++;
         if (this.pendingTarget >= 0) {
            this.resumeToTarget.set(this.resumeToTarget.size() - 1, this.currentTick + 1 - this.pendingTarget);
            this.pendingTarget = -1;
         }
         if (this.log.size() < 4000) {
            this.log.add((this.currentTick + 1) + " target " + kind + " " + block.toShortString() + " path " + pathPoints);
         }
      }

      @Override
      public void noTarget() {
         this.noTargetSearches++;
         if (this.log.size() < 4000) {
            this.log.add((this.currentTick + 1) + " nothing found");
         }
      }

      @Override
      public void targetSkipped(BlockPos block, String reason) {
         this.skips.merge(reason, 1, Integer::sum);
         if (this.log.size() < 4000) {
            this.log.add((this.currentTick + 1) + " skip " + block.toShortString() + " " + reason);
         }
      }

      @Override
      public void targetGone(BlockPos block) {
         this.targetsGone++;
      }

      @Override
      public void replanned() {
         this.replans++;
         if (this.log.size() < 4000) {
            this.log.add((this.currentTick + 1) + " route planned again");
         }
      }

      @Override
      public void digRouteSearched(int spots) {
         this.digSearches++;
         this.digSpots += spots;
      }

      @Override
      public void resetByTeleport() {
         // Measured from the tick the teleport arrives (the next tick number, as currentTick lags by one at packet time).
         this.pendingTarget = this.currentTick;
         this.pendingBreak = this.currentTick;
         this.resumeToTarget.add(-1);
         this.resumeToBreak.add(-1);
      }
   }
}
