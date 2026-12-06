package io.github.worldautofish;

import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.ClipContext.Block;
import net.minecraft.world.level.ClipContext.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult.Type;

/**
 * Finds where to fish on an island: the spot on the shore that is quickest to walk to (by the
 * real walking route, not a straight line) and from which a cast lands in open water.
 */
final class ShoreSpotFinder {
   /** How far (blocks, sideways) from the start the search looks. */
   static final double SEARCH_RADIUS = 56.0;
   /** Most standing spots one search looks at. */
   static final int MAX_NODES = 45000;
   private static final int[][] FACES = new int[][]{{0, 1}, {1, 0}, {0, -1}, {-1, 0}};
   private static final float[] CAST_PITCHES = new float[]{44.0F, 41.0F, 38.0F, 35.0F, 47.0F, 32.0F};
   private static final double MIN_DROP_REACH = 1.4;
   /** Water cells (of 25 around where the bobber lands) needed: skips fountains, ditches and puddles. */
   private static final int MIN_OPEN_WATER = 12;
   /** Deepest drop (blocks) walked off into water below, as on the void island. */
   static final int MAX_DROP = 160;
   /** A drop of more than this into the water counts as walking into the void. */
   static final double VOID_DROP = 1.5;
   /** Walking off into the void water wins over stepping into water that is up to this many blocks closer. */
   static final double VOID_DROP_BONUS = 40.0;
   /** Fishing from inside the water: looking straight ahead. */
   static final float WATER_PITCH = 0.0F;

   private ShoreSpotFinder() {
   }

   /** Up to this far (blocks) from where the search starts, farther counts as quieter. */
   static final double QUIET_FAR = 40.0;
   /** Other players closer than this to a spot (blocks) make it less quiet, the closer the more. */
   static final double QUIET_CROWD = 32.0;
   /** The spot chosen before on this island wins over others worth up to this much more (so a new search goes back to it). */
   static final double QUIET_KEEP = 25.0;

   /**
    * Starts a search for a quiet spot from where the player stands: away from {@code landing}
    * (where players arrive on the island) and from the other players around, within a longer
    * walk; the spot chosen before on this island ({@code previous}, or null) is kept unless
    * someone came near it. Run it with {@link Search#step}.
    */
   static Search searchQuiet(ClientLevel level, LocalPlayer player, Vec3 landing, Vec3 previous) {
      List<Vec3> others = new java.util.ArrayList<>();
      for (net.minecraft.world.entity.player.Player other : level.players()) {
         if (other != player && !other.isSpectator()) {
            others.add(other.position());
         }
      }
      return new Search(new IslandTerrain(level, player, WalkPath.ground(level, player)), player.position(), player.getEyeHeight(), false, others,
         landing != null ? landing : player.position(), previous);
   }

   /** Starts a search from where the player stands. Run it with {@link Search#step}. */
   static Search search(ClientLevel level, LocalPlayer player) {
      return new Search(new IslandTerrain(level, player, WalkPath.ground(level, player)), player.position(), player.getEyeHeight());
   }

   /**
    * Starts a search for the nearest place to walk into the water (the void island): an edge to
    * walk off into the water below, or a shore to step into. Run it with {@link Search#step}.
    */
   static Search searchWaterEntry(ClientLevel level, LocalPlayer player) {
      return new Search(new IslandTerrain(level, player, WalkPath.ground(level, player)), player.position(), player.getEyeHeight(), true);
   }

   /** What a block is to someone looking at how the water lies. */
   static final int CELL_AIR = 0;
   static final int CELL_WATER = 1;
   static final int CELL_SOLID = 2;
   /** A portal block (end portal or gateway): the "void" that the void island lays over its water. */
   static final int CELL_PORTAL = 3;
   /** Any other block that can be walked through. */
   static final int CELL_COVER = 4;
   /** The water is looked at this far around (blocks), in every second column each way. */
   private static final int WATER_RADIUS = 40;
   private static final int WATER_STEP = 2;
   /** From this far above the feet (a player on the bottom of deep water is far below its surface)... */
   private static final int WATER_ABOVE = 32;
   /** ...to this far below (the void island's water can lie well below its walls). */
   private static final int WATER_BELOW = 48;

   interface Cells {
      int at(int x, int y, int z);
   }

   /**
    * How the water around a place lies, counted in columns looked at: under portal blocks (the
    * void), under some other cover that can be walked through, or open to the air above it.
    * Water under a solid roof (a bridge, leaves, a lily pad) is in none of the three.
    */
   record Water(int portal, int cover, int open) {
      /**
       * The water lies under the void: portal blocks over it, or some other cover over nearly all
       * of it. There is nothing to cast into from the shore; the fishing is done inside the water.
       */
      boolean underVoid() {
         // A portal someone built over a corner of an open sea is not the void: more of the water
         // has to lie under portal blocks than in the open.
         return this.portal >= 4 && this.portal >= this.open || this.cover >= 12 && this.cover >= 4 * this.open;
      }

      /** Plenty of water open to the air and little of it covered: an island fished from the shore. */
      boolean clearlyOpen() {
         return this.open >= 12 && (this.portal + this.cover) * 4 <= this.open;
      }

      /** More of the water is covered than open (a weaker sign of the void than {@link #underVoid}). */
      boolean mostlyCovered() {
         int covered = this.portal + this.cover;
         return covered >= 2 && covered >= this.open;
      }
   }

   /** Looks at how the water around the player lies. */
   static Water water(ClientLevel level, LocalPlayer player) {
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      return water((x, y, z) -> {
         if (y < level.getMinY() || !level.hasChunk(x >> 4, z >> 4)) {
            return CELL_SOLID;
         }
         pos.set(x, y, z);
         BlockState state = level.getBlockState(pos);
         if (state.isAir()) {
            return CELL_AIR;
         }
         FluidState fluid = state.getFluidState();
         if (fluid.is(FluidTags.WATER)) {
            return CELL_WATER;
         }
         if (!fluid.isEmpty() || !state.getCollisionShape(level, pos).isEmpty()) {
            return CELL_SOLID;
         }
         if (state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)) {
            return CELL_PORTAL;
         }
         // Invisible helper blocks are no cover.
         return state.is(Blocks.LIGHT) || state.is(Blocks.STRUCTURE_VOID) ? CELL_AIR : CELL_COVER;
      }, Mth.floor(player.getX()), Mth.floor(player.getY()), Mth.floor(player.getZ()));
   }

   static Water water(Cells cells, int px, int py, int pz) {
      int underPortal = 0;
      int underCover = 0;
      int open = 0;
      for (int dx = -WATER_RADIUS; dx <= WATER_RADIUS; dx += WATER_STEP) {
         for (int dz = -WATER_RADIUS; dz <= WATER_RADIUS; dz += WATER_STEP) {
            // Down the column to the first water. A cover counts when only air or more cover lies
            // between it and the water; water counts as open when there is air right above it and
            // nothing solid higher up.
            boolean cover = false;
            boolean portal = false;
            boolean roof = false;
            int above = -1;
            for (int y = py + WATER_ABOVE; y >= py - WATER_BELOW; y--) {
               int cell = cells.at(px + dx, y, pz + dz);
               if (cell == CELL_WATER) {
                  if (portal) {
                     underPortal++;
                  } else if (cover) {
                     underCover++;
                  } else if (above == CELL_AIR && !roof) {
                     open++;
                  }
                  break;
               } else if (cell == CELL_SOLID) {
                  if (y < py - 2) {
                     // The ground (or the bottom of the water the player stands in): nothing more below.
                     break;
                  }
                  cover = false;
                  portal = false;
                  roof = true;
               } else if (cell != CELL_AIR) {
                  cover = true;
                  portal |= cell == CELL_PORTAL;
               }
               above = cell;
            }
         }
      }
      return new Water(underPortal, underCover, open);
   }

   static Spot aim(ClientLevel level, LocalPlayer player) {
      return aim(new IslandTerrain(level, player, WalkPath.ground(level, player)), player.position(), player.getEyeHeight());
   }

   /**
    * Looks at standing spots in order of walking distance and keeps the best fishing spot. Once
    * every remaining spot is farther to walk than the best one found costs, the search ends.
    */
   static final class Search {
      private final Terrain terrain;
      private final double eyeHeight;
      private final WalkPath.Flood flood;
      private final boolean intoWater;
      /** Quiet mode: other players' positions (null: the nearest spot wins, as before). */
      private final List<Vec3> others;
      /** Quiet mode: where players arrive (farther from it is quieter), and the spot chosen before (or null). */
      private final Vec3 anchor;
      private final Vec3 previous;
      private Spot best;
      private WalkPath.Visit bestVisit;
      private double bestScore = Double.POSITIVE_INFINITY;
      private boolean done;

      Search(Terrain terrain, Vec3 from, double eyeHeight) {
         this(terrain, from, eyeHeight, false);
      }

      /** With {@code intoWater}, looks for where to walk into the water instead of where to fish from the shore. */
      Search(Terrain terrain, Vec3 from, double eyeHeight, boolean intoWater) {
         this(terrain, from, eyeHeight, intoWater, null);
      }

      /** With {@code others} (other players' positions), looks for a quiet spot instead of the nearest one. */
      Search(Terrain terrain, Vec3 from, double eyeHeight, boolean intoWater, List<Vec3> others) {
         this(terrain, from, eyeHeight, intoWater, others, from, null);
      }

      Search(Terrain terrain, Vec3 from, double eyeHeight, boolean intoWater, List<Vec3> others, Vec3 anchor, Vec3 previous) {
         this.others = others;
         this.anchor = anchor;
         this.previous = previous;
         this.terrain = terrain;
         this.eyeHeight = eyeHeight;
         this.intoWater = intoWater;
         this.flood = WalkPath.flood(terrain.ground(), from, SEARCH_RADIUS, MAX_NODES);
      }

      /** Looks at up to {@code budget} more spots; true once the search is over. */
      boolean step(int budget) {
         for (int i = 0; i < budget && !this.done; i++) {
            WalkPath.Visit visit = this.flood.next();
            // The lowest score a spot this far along could still get: stop once that cannot beat the best.
            double floor = this.others != null ? visit == null ? 0.0 : visit.cost() * 0.3 - QUIET_FAR - (this.previous != null ? QUIET_KEEP : 0.0)
               : visit == null ? 0.0 : visit.cost() - (this.intoWater ? VOID_DROP_BONUS : 0.0);
            if (visit == null || floor > this.bestScore) {
               this.done = true;
               break;
            }
            if (this.intoWater) {
               Entry entry = waterEntry(this.terrain, visit.node().center());
               if (entry != null) {
                  double score = visit.cost() - (entry.drop() > VOID_DROP ? VOID_DROP_BONUS : 0.0);
                  if (score < this.bestScore) {
                     this.bestScore = score;
                     this.best = entry.spot();
                     this.bestVisit = visit;
                  }
               }
               continue;
            }
            Spot spot = aim(this.terrain, visit.node().center(), this.eyeHeight);
            if (spot == null) {
               continue;
            }
            double score = this.others != null ? this.quietScore(visit, spot) : visit.cost() + Math.abs(spot.pitch() - 44.0F) * 0.12;
            if (score < this.bestScore) {
               this.bestScore = score;
               this.best = spot;
               this.bestVisit = visit;
            }
         }
         return this.done;
      }

      /**
       * Lower is better: a longer walk costs a little, being farther from the landing (up to
       * {@link #QUIET_FAR}) helps, every other player near the spot costs more the closer they
       * are, and the spot chosen before on this island gets {@link #QUIET_KEEP} off.
       */
      private double quietScore(WalkPath.Visit visit, Spot spot) {
         Vec3 feet = visit.node().center();
         double away = Math.min(QUIET_FAR, Math.hypot(feet.x - this.anchor.x, feet.z - this.anchor.z));
         double keep = this.previous != null && Math.hypot(feet.x - this.previous.x, feet.z - this.previous.z) < 1.5
            && Math.abs(feet.y - this.previous.y) < 1.0 ? QUIET_KEEP : 0.0;
         double crowd = 0.0;
         for (Vec3 other : this.others) {
            double d = Math.hypot(feet.x - other.x, feet.z - other.z);
            if (d < QUIET_CROWD) {
               crowd += QUIET_CROWD - d;
            }
         }
         return visit.cost() * 0.3 - away - keep + crowd * 1.5 + Math.abs(spot.pitch() - 44.0F) * 0.12;
      }

      /** The chosen spot and the route to it, or null when there is no fishing spot in range. */
      Plan result() {
         return this.best == null ? null : new Plan(this.best, this.flood.pathTo(this.bestVisit), this.intoWater);
      }

      int looked() {
         return this.flood.settled();
      }
   }

   /** A way into the water from a standing spot, and how far down the water is. */
   record Entry(Spot spot, double drop) {
   }

   /**
    * The best way to walk from {@code feet} straight into open water: off an edge into water
    * below (the void island) or into water at the same level. The spot's yaw is the way to walk,
    * and the way to face while fishing; null when no side of this spot leads into open water.
    */
   static Entry waterEntry(Terrain terrain, Vec3 feet) {
      int x = Mth.floor(feet.x);
      int z = Mth.floor(feet.z);
      Entry best = null;
      double bestScore = Double.NEGATIVE_INFINITY;
      for (int[] face : FACES) {
         int fx = face[0];
         int fz = face[1];
         double surface = terrain.entryWater(x + fx, z + fz, feet.y);
         if (!Double.isFinite(surface)) {
            continue;
         }
         // Walking off keeps the player moving a few blocks out before landing: those columns have
         // to be open all the way down to the same water too (no ledge or overhang to land on).
         boolean clear = true;
         for (int k = 2; k <= 4 && clear; k++) {
            double below = terrain.entryWater(x + fx * k, z + fz * k, feet.y);
            clear = Double.isFinite(below) && Math.abs(below - surface) < 0.2;
         }
         if (!clear) {
            continue;
         }
         // The water has to carry on ahead, so a cast straight in front lands in it.
         int ahead = 0;
         for (int k = 2; k <= 6; k++) {
            if (wetAt(terrain, new Vec3(x + fx * k + 0.5, surface, z + fz * k + 0.5), surface)) {
               ahead++;
            }
         }
         if (ahead < 4 || openWater(terrain, new Vec3(x + fx * 2 + 0.5, surface, z + fz * 2 + 0.5), surface) < MIN_OPEN_WATER) {
            continue;
         }
         double drop = feet.y - surface;
         double score = ahead + (drop > VOID_DROP ? 10.0 : 0.0);
         if (score > bestScore) {
            float yaw = (float)Math.toDegrees(Math.atan2(-fx, fz));
            best = new Entry(new Spot(feet, yaw, WATER_PITCH), drop);
            bestScore = score;
         }
      }
      return best;
   }

   /** The best way to cast from {@code feet}, or null when no cast from there lands in open water. */
   static Spot aim(Terrain terrain, Vec3 feet, double eyeHeight) {
      int x = Mth.floor(feet.x);
      int z = Mth.floor(feet.z);
      int y = Mth.floor(feet.y);
      Vec3 eye = feet.add(0.0, eyeHeight, 0.0);
      Spot best = null;
      double bestScore = Double.NEGATIVE_INFINITY;
      for (int[] face : FACES) {
         int fx = face[0];
         int fz = face[1];
         double water = waterNear(terrain, x + fx, y, z + fz);
         if (!Double.isFinite(water) || water > feet.y + 0.15 || water < feet.y - 1.25) {
            continue;
         }
         for (float pitch : CAST_PITCHES) {
            double reach = (eye.y - water + 0.03) / Math.tan(Math.toRadians(pitch));
            Vec3 lookPoint = new Vec3(feet.x + fx * reach, water - 0.04, feet.z + fz * reach);
            if (!wetAt(terrain, lookPoint, water) || !terrain.clearRay(eye, lookPoint)) {
               continue;
            }
            Drop drop = dropToWater(feet, eyeHeight, water, pitch, fx, fz);
            if (drop == null
               || drop.horizontalReach() < MIN_DROP_REACH
               || !wetAt(terrain, drop.landing(), water)
               || !terrain.clearRay(eye.add(0.0, -0.3, 0.0), drop.landing())
               || terrain.currentCarriesBack(drop.landing(), feet)
               || openWater(terrain, drop.landing(), water) < MIN_OPEN_WATER) {
               continue;
            }
            double score = drop.horizontalReach() - Math.abs(pitch - 44.0F) * 0.2;
            if (score > bestScore) {
               float yaw = (float)Math.toDegrees(Math.atan2(-fx, fz));
               best = new Spot(feet, yaw, pitch);
               bestScore = score;
            }
         }
      }
      return best;
   }

   /** Water cells at the same level in the 5 x 5 area around a point. */
   private static int openWater(Terrain terrain, Vec3 point, double level) {
      int count = 0;
      int px = Mth.floor(point.x);
      int pz = Mth.floor(point.z);
      for (int dx = -2; dx <= 2; dx++) {
         for (int dz = -2; dz <= 2; dz++) {
            if (wetAt(terrain, new Vec3(px + dx + 0.5, level, pz + dz + 0.5), level)) {
               count++;
            }
         }
      }
      return count;
   }

   private static double waterNear(Terrain terrain, int x, int y, int z) {
      for (int level = y; level >= y - 2; level--) {
         double surface = terrain.waterSurface(x, level, z);
         if (Double.isFinite(surface)) {
            return surface;
         }
      }
      return Double.NaN;
   }

   private static boolean wetAt(Terrain terrain, Vec3 point, double level) {
      double surface = waterNear(terrain, Mth.floor(point.x), Mth.floor(level), Mth.floor(point.z));
      return Double.isFinite(surface) && Math.abs(surface - level) < 0.2;
   }

   /** Where a bobber cast at this pitch first reaches the water (a simple flight model). */
   private static Drop dropToWater(Vec3 feet, double eyeHeight, double water, float pitch, int fx, int fz) {
      double travelled = 0.0;
      double y = feet.y + eyeHeight - 0.3;
      double radians = Math.toRadians(pitch);
      double speed = 0.3 * Math.cos(radians);
      double rise = 0.1 - 0.3 * Math.sin(radians);
      for (int tick = 0; tick < 20; tick++) {
         double before = y;
         rise -= 0.04;
         y += rise;
         if (y <= water) {
            double reach = travelled + speed * (before - water) / (before - y);
            return new Drop(new Vec3(feet.x + fx * reach, water - 0.02, feet.z + fz * reach), reach);
         }
         travelled += speed;
         speed *= 0.98;
         rise *= 0.98;
      }
      return null;
   }

   private record Drop(Vec3 landing, double horizontalReach) {
   }

   private record IslandTerrain(ClientLevel level, LocalPlayer player, WalkPath.Ground ground) implements Terrain {
      @Override
      public double entryWater(int x, int z, double feetY) {
         if (!this.level.hasChunk(x >> 4, z >> 4)) {
            return Double.NaN;
         }
         int feetBlock = Mth.floor(feetY + 0.01);
         BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
         // Room to walk in at head height.
         pos.set(x, feetBlock + 1, z);
         if (!this.level.getBlockState(pos).getCollisionShape(this.level, pos).isEmpty()) {
            return Double.NaN;
         }
         int bottom = Math.max(this.level.getMinY(), feetBlock - MAX_DROP);
         for (int y = feetBlock; y >= bottom; y--) {
            pos.set(x, y, z);
            FluidState fluid = this.level.getFluidState(pos);
            if (fluid.is(FluidTags.WATER)) {
               double surface = y + fluid.getHeight(this.level, pos);
               return surface <= feetY + 0.2 ? surface : Double.NaN;
            }
            if (!fluid.isEmpty() || !this.level.getBlockState(pos).getCollisionShape(this.level, pos).isEmpty()) {
               return Double.NaN; // ground, or lava, before any water
            }
         }
         return Double.NaN;
      }

      @Override
      public double waterSurface(int x, int y, int z) {
         if (!this.level.hasChunk(x >> 4, z >> 4)) {
            return Double.NaN;
         }
         BlockPos pos = new BlockPos(x, y, z);
         FluidState fluid = this.level.getFluidState(pos);
         return fluid.is(FluidTags.WATER) ? y + fluid.getHeight(this.level, pos) : Double.NaN;
      }

      @Override
      public boolean clearRay(Vec3 from, Vec3 to) {
         return this.level.clip(new ClipContext(from, to, Block.COLLIDER, Fluid.NONE, this.player)).getType() == Type.MISS;
      }

      @Override
      public boolean currentCarriesBack(Vec3 landing, Vec3 feet) {
         BlockPos pos = BlockPos.containing(landing);
         Vec3 flow = this.level.getFluidState(pos).getFlow(this.level, pos);
         return flow.x * (feet.x - landing.x) + flow.z * (feet.z - landing.z) > 0.05;
      }
   }

   /** Where to go and the route there; {@code intoWater} when the spot is an edge to walk off into the water. */
   record Plan(Spot spot, List<Vec3> path, boolean intoWater) {
   }

   record Spot(Vec3 feet, float yaw, float pitch) {
   }

   interface Terrain {
      WalkPath.Ground ground();

      double waterSurface(int x, int y, int z);

      boolean clearRay(Vec3 from, Vec3 to);

      boolean currentCarriesBack(Vec3 landing, Vec3 feet);

      /**
       * The water surface a player walking from feet height {@code feetY} into column (x, z) ends
       * up in: water at that level, or water below an open drop. NaN when ground (or anything
       * solid) comes first, or there is no water within {@link #MAX_DROP} blocks.
       */
      double entryWater(int x, int z, double feetY);
   }
}
