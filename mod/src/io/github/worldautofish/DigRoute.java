package io.github.worldautofish;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * A way to coal that may go through stone and cobblestone: a search over the miner's
 * {@link MineGrid}, block by block and nearest first (by ticks), where a step into a neighbouring
 * column is allowed when the cells the body needs there are open or can be dug (stone,
 * cobblestone, coal; never anything else), and costs the walk plus the time to dig them. It ends at
 * the spot that finishes soonest: the {@link Goal} says, for each spot, which coal could be dug to
 * from there and in how many ticks (all buried coal near the player is searched for at once).
 *
 * <p>It is used where walking alone does not get there: coal buried deeper than reach, and a
 * player in a hole or tunnel it dug that no walking route leaves. Steps are level, one block up
 * (a jump, with head room above) or one block down, along the four sides; the ground of each spot
 * must be a full block that is not dug. The grid treats full blocks only, which is what mines are
 * made of; slabs, stairs and the like stop it.
 */
final class DigRoute {
   private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
   /** Ticks a block takes to walk, and extra for a jump up or a step down. */
   private static final double WALK_TICKS = 1.0 / PathSteering.WALK;
   private static final double JUMP_TICKS = 5.0;
   private static final double DROP_TICKS = 2.0;
   /** Aiming and the game's destroy delay, per block dug. */
   private static final double DIG_OVERHEAD = 8.0;

   /** A spot to move into, and the blocks to dig first (top first, so each is in sight when it is its turn). */
   record Step(int x, int y, int z, long[] dig) {
      Vec3 feet() {
         return new Vec3(this.x + 0.5, this.y, this.z + 0.5);
      }
   }

   /** The spot the player's feet were in (BlockPos.asLong). */
   final long start;
   /** The steps (not counting where the player is) and the estimated ticks for them and the dig to the coal from the last spot. */
   final List<Step> steps;
   final double ticks;
   /** The ticks of the dig to the coal from the last spot. */
   final double endTicks;
   /** Which of the goals it reaches (as numbered by the {@link Goal}). */
   final int goal;

   private DigRoute(long start, List<Step> steps, double ticks, double endTicks, int goal) {
      this.start = start;
      this.steps = steps;
      this.ticks = ticks;
      this.endTicks = endTicks;
      this.goal = goal;
   }

   /**
    * What a spot along the way is worth as the end, reached in {@code ticks}: the estimate to rank
    * it by (the ticks to finish there, scaled by how much the coal is worth), or NaN when it will
    * not do. The goal it is for and the ticks of the dig there are read back right after.
    */
   interface Goal {
      double end(int x, int y, int z, double ticks);
   }

   /**
    * Search state kept between searches (one per miner): arrays over the grid's cells, so a search
    * allocates nothing but its result.
    */
   static final class Search {
      private final double[] cost = new double[MineGrid.SIZE];
      private final int[] parent = new int[MineGrid.SIZE];
      private final int[] stamp = new int[MineGrid.SIZE];
      private int run;
      // The open list: a binary heap of (priority, cell, cost, end ticks or NaN).
      private double[] priority = new double[256];
      private int[] cell = new int[256];
      private double[] heapCost = new double[256];
      private double[] heapEnd = new double[256];
      private int[] heapGoal = new int[256];
      private int size;
      /** Spots taken off the open list by the last search (for the planner's counters). */
      int popped;

      private void push(double p, int c, double g, double end, int goal) {
         if (this.size == this.priority.length) {
            int n = this.size * 2;
            this.priority = java.util.Arrays.copyOf(this.priority, n);
            this.cell = java.util.Arrays.copyOf(this.cell, n);
            this.heapCost = java.util.Arrays.copyOf(this.heapCost, n);
            this.heapEnd = java.util.Arrays.copyOf(this.heapEnd, n);
            this.heapGoal = java.util.Arrays.copyOf(this.heapGoal, n);
         }
         int i = this.size++;
         while (i > 0) {
            int up = (i - 1) >> 1;
            if (this.priority[up] <= p) {
               break;
            }
            this.move(up, i);
            i = up;
         }
         this.priority[i] = p;
         this.cell[i] = c;
         this.heapCost[i] = g;
         this.heapEnd[i] = end;
         this.heapGoal[i] = goal;
      }

      /** Removes the top entry (read it first). */
      private void pop() {
         int last = --this.size;
         if (last == 0) {
            return;
         }
         double p = this.priority[last];
         int i = 0;
         while (true) {
            int child = 2 * i + 1;
            if (child >= last) {
               break;
            }
            if (child + 1 < last && this.priority[child + 1] < this.priority[child]) {
               child++;
            }
            if (this.priority[child] >= p) {
               break;
            }
            this.move(child, i);
            i = child;
         }
         this.move(last, i);
      }

      private void move(int from, int to) {
         this.priority[to] = this.priority[from];
         this.cell[to] = this.cell[from];
         this.heapCost[to] = this.heapCost[from];
         this.heapEnd[to] = this.heapEnd[from];
         this.heapGoal[to] = this.heapGoal[from];
      }

      private double cost(int i) {
         return this.stamp[i] == this.run ? this.cost[i] : Double.POSITIVE_INFINITY;
      }

      private void set(int i, double g, int from) {
         this.stamp[i] = this.run;
         this.cost[i] = g;
         this.parent[i] = from;
      }

      /**
       * The best dig route (by the {@link Goal}'s estimate) from the spot the feet are in to a spot
       * {@code goal} accepts, the nearest spots (by ticks) first, at most {@code budget} of them
       * within the grid. {@code chosen} and {@code chosenEnd} read back which goal the last
       * accepted spot was for and the ticks of its dig. Null when there is none.
       */
      DigRoute find(MineGrid grid, Vec3 feet, double fillerTicks, Goal goal, java.util.function.IntSupplier chosen,
         java.util.function.DoubleSupplier chosenEnd, int budget) {
         this.popped = 0;
         int sx = Mth.floor(feet.x);
         int sy = Mth.floor(feet.y + 1.0E-3);
         int sz = Mth.floor(feet.z);
         int start = grid.indexOf(sx, sy, sz);
         if (start < 0) {
            return null;
         }
         if (++this.run == 0) {
            java.util.Arrays.fill(this.stamp, 0);
            this.run = 1;
         }
         this.size = 0;
         this.set(start, 0.0, -1);
         this.push(0.0, start, 0.0, Double.NaN, -1);
         while (this.size > 0 && this.popped < budget) {
            int at = this.cell[0];
            double g = this.heapCost[0];
            double endTicks = this.heapEnd[0];
            int goalIndex = this.heapGoal[0];
            this.pop();
            if (!Double.isNaN(endTicks)) {
               return this.build(grid, start, at, g + endTicks, endTicks, goalIndex);
            }
            if (g > this.cost(at)) {
               continue;
            }
            this.popped++;
            int x = grid.xOf(at);
            int y = grid.yOf(at);
            int z = grid.zOf(at);
            double rank = goal.end(x, y, z, g);
            if (!Double.isNaN(rank)) {
               this.push(rank, at, g, chosenEnd.getAsDouble(), chosen.getAsInt());
            }
            for (int[] side : SIDES) {
               int nx = x + side[0];
               int nz = z + side[1];
               for (int dy = -1; dy <= 1; dy++) {
                  int next = grid.indexOf(nx, y + dy, nz);
                  if (next < 0) {
                     continue;
                  }
                  double step = stepCost(grid, x, y, z, nx, y + dy, nz, fillerTicks);
                  if (Double.isNaN(step)) {
                     continue;
                  }
                  double cost = g + step;
                  if (cost < this.cost(next)) {
                     this.set(next, cost, at);
                     this.push(cost, next, cost, Double.NaN, -1);
                  }
               }
            }
         }
         return null;
      }

      private DigRoute build(MineGrid grid, int start, int last, double ticks, double endTicks, int goal) {
         it.unimi.dsi.fastutil.ints.IntArrayList cells = new it.unimi.dsi.fastutil.ints.IntArrayList();
         for (int i = last; i != start; i = this.parent[i]) {
            cells.add(i);
         }
         List<Step> steps = new ArrayList<>();
         int px = grid.xOf(start);
         int py = grid.yOf(start);
         int pz = grid.zOf(start);
         long startKey = BlockPos.asLong(px, py, pz);
         for (int k = cells.size() - 1; k >= 0; k--) {
            int i = cells.getInt(k);
            int x = grid.xOf(i);
            int y = grid.yOf(i);
            int z = grid.zOf(i);
            LongArrayList dig = new LongArrayList();
            bodyCells(px, py, pz, x, y, z, dig);
            dig.removeIf((long cell) -> grid.code(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell)) == MineGrid.OPEN);
            steps.add(new Step(x, y, z, dig.toLongArray()));
            px = x;
            py = y;
            pz = z;
         }
         return new DigRoute(startKey, steps, ticks, endTicks, goal);
      }
   }

   /** Ticks to move from feet cell (x, y, z) to (nx, ny, nz) (one side over, at most a block up or down), NaN when it cannot be done. */
   private static double stepCost(MineGrid grid, int x, int y, int z, int nx, int ny, int nz, double fillerTicks) {
      if (!ground(grid.code(nx, ny - 1, nz))) {
         return Double.NaN;
      }
      double cost = WALK_TICKS;
      int top;
      if (ny > y) {
         // A jump: head room above, then the body's two cells over there.
         double above = dig(grid, x, y + 2, z, fillerTicks);
         if (Double.isNaN(above)) {
            return Double.NaN;
         }
         cost += above + JUMP_TICKS;
         top = ny + 1;
      } else {
         // Level, or walking over and dropping a block: the body passes at the current height.
         top = y + 1;
         if (ny < y) {
            cost += DROP_TICKS;
         }
      }
      for (int cy = ny; cy <= top; cy++) {
         double d = dig(grid, nx, cy, nz, fillerTicks);
         if (Double.isNaN(d)) {
            return Double.NaN;
         }
         cost += d;
      }
      return cost;
   }

   /**
    * Ticks to get a cell out of the way: none when open, the dig when stone, cobblestone or coal,
    * NaN otherwise. A fluid or other hazard (MineGrid.HAZARD) is never gone through, and a block
    * beside a fluid, fire or cobweb is not dug (the fluid would flow into the way).
    */
   private static double dig(MineGrid grid, int x, int y, int z, double fillerTicks) {
      return switch (grid.code(x, y, z)) {
         case MineGrid.OPEN -> 0.0;
         case MineGrid.FILLER -> besideHazard(grid, x, y, z) ? Double.NaN : fillerTicks + DIG_OVERHEAD;
         // Coal on the way is mined anyway: it costs only the aiming.
         case MineGrid.COAL -> besideHazard(grid, x, y, z) ? Double.NaN : DIG_OVERHEAD;
         default -> Double.NaN;
      };
   }

   /** A side of the cell touches a fluid, fire or the like (a hazard that is not a full block). */
   private static boolean besideHazard(MineGrid grid, int x, int y, int z) {
      return openHazard(grid.code(x + 1, y, z)) || openHazard(grid.code(x - 1, y, z)) || openHazard(grid.code(x, y + 1, z))
         || openHazard(grid.code(x, y - 1, z)) || openHazard(grid.code(x, y, z + 1)) || openHazard(grid.code(x, y, z - 1));
   }

   private static boolean openHazard(byte code) {
      return MineGrid.hazard(code) && MineGrid.shape(code) != MineGrid.SOLID;
   }

   /** Ground to stand on: a full block that is not a hazard (magma is one). */
   static boolean ground(byte code) {
      return code == MineGrid.FILLER || code == MineGrid.COAL || code == MineGrid.SOLID;
   }

   /**
    * The cells the body passes through stepping from feet cell (px, py, pz) to (x, y, z), top
    * first: the head room above the start for a jump, then the cells over there from the height
    * the body passes at down to the feet. All must be open (or dug) for the step.
    */
   static void bodyCells(int px, int py, int pz, int x, int y, int z, LongArrayList into) {
      if (y > py) {
         into.add(BlockPos.asLong(px, py + 2, pz));
      }
      for (int cy = Math.max(y + 1, py + 1); cy >= y; cy--) {
         into.add(BlockPos.asLong(x, cy, z));
      }
   }
}
