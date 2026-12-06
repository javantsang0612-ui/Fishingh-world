package io.github.worldautofish;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction.Axis;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Walking routes over the blocks a player can stand on.
 *
 * <p>Routes are found with A* over standing spots and then straightened: every stretch that can
 * be walked in a straight line (also up and down slabs, stairs and gentle slopes) becomes one
 * segment, so the player walks the way a person would instead of zig-zagging block by block.
 * Spots next to drops, water and walls cost a little more, so routes keep to the middle of
 * paths, and jumps cost extra, so the player only jumps where it saves real distance.
 */
public final class WalkPath {
   private static final int MAX_VISITED = 7000;
   /** Search budget for long walks such as to the fish vendor. */
   private static final int NEAR_BUDGET = 16000;
   private static final double MAX_STEP_UP = 1.05;
   private static final double MAX_STEP_DOWN = 1.25;
   /** Highest rise walked without jumping (stairs, slabs). */
   private static final double STEP_HEIGHT = 0.6;
   private static final double MAX_DIRECT_DISTANCE_SQUARED = 48.0 * 48.0;
   /** Waypoints a straight shortcut may skip. */
   private static final int MAX_SHORTCUT_NODES = 24;
   /** Extra cost for each side of a spot that drops away or is blocked. */
   private static final double EDGE_COST = 0.35;
   private static final double JUMP_COST = 0.9;
   private static final double DROP_COST = 0.3;
   /** Shortcuts keep this far (blocks, sideways) from drops and water. */
   private static final double SHORTCUT_MARGIN = 0.3;
   private static final int[][] MOVES = new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
   private static final int[][] SIDES = new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
   private static final Node NO_NODE = new Node(0, Integer.MIN_VALUE, 0);
   private final WalkPath.Ground ground;
   /**
    * Standing spots looked up so far, by packed block position. (A fastutil map: it mixes the key's
    * bits, where java.util.HashMap's Long hash folded the packed x and z onto each other and piled
    * neighbouring spots into the same buckets.)
    */
   private final Long2ObjectOpenHashMap<Node> standing = new Long2ObjectOpenHashMap<>();
   private final HashMap<Node, Double> edgeCosts = new HashMap<>();

   private WalkPath(WalkPath.Ground ground) {
      this.ground = ground;
   }

   static List<Vec3> find(ClientLevel level, LocalPlayer player, Vec3 target) {
      return find(ground(level, player), player.position(), target);
   }

   static WalkPath.Ground ground(ClientLevel level, LocalPlayer player) {
      return new WalkPath.WorldGround(level, player);
   }

   static List<Vec3> find(WalkPath.Ground ground, Vec3 from, Vec3 target) {
      return new WalkPath(ground).find(from, target);
   }

   /**
    * A path to any standing spot within {@code radius} blocks (horizontally) of {@code target}.
    * When the target is too far for one search, the path ends at the closest point reached,
    * so the caller can walk there and search again. Empty when no progress is possible.
    */
   static List<Vec3> findNear(ClientLevel level, LocalPlayer player, Vec3 target, double radius) {
      return new WalkPath(ground(level, player)).searchNear(player.position(), target, radius, NEAR_BUDGET);
   }

   static List<Vec3> findNear(WalkPath.Ground ground, Vec3 from, Vec3 target, double radius) {
      return new WalkPath(ground).searchNear(from, target, radius, NEAR_BUDGET);
   }

   /**
    * The same search as {@link #findNear(ClientLevel, LocalPlayer, Vec3, double)}, run a few
    * milliseconds at a time (see {@link NearSearch#step}) so a long search does not freeze the game.
    */
   static NearSearch nearSearch(ClientLevel level, LocalPlayer player, Vec3 target, double radius) {
      return new WalkPath(ground(level, player)).new NearSearch(player.position(), target, radius, NEAR_BUDGET);
   }

   static NearSearch nearSearch(WalkPath.Ground ground, Vec3 from, Vec3 target, double radius) {
      return new WalkPath(ground).new NearSearch(from, target, radius, NEAR_BUDGET);
   }

   /** A search spreading out from {@code from} in order of walking cost, a little per call. */
   static Flood flood(WalkPath.Ground ground, Vec3 from, double radius, int maxNodes) {
      return new WalkPath(ground).new Flood(from, radius, maxNodes);
   }

   /** Whether a standing spot (feet position) will do, for {@link #toStand}. */
   public interface StandTest {
      boolean ok(Vec3 feet);
   }

   /**
    * The cheapest walk from {@code from} to a standing spot from which a block can be worked on:
    * an A* search over standing spots (the same moves and costs as {@link #find}) toward
    * {@code aim}, that ends at the first spot it takes off its list whose eye ({@code eyeHeight}
    * above the feet) is within {@code reach} of {@code aim} and that passes {@code test}. So the
    * spot is found by the same search as the way there, instead of listing spots first and then
    * searching a way to each.
    *
    * @param budget spots searched at most
    * @param maxTests spots given to {@code test} at most (each may cost raycasts)
    * @param radius how far (horizontally) from {@code from} the search may go
    * @return the straightened route, empty when no such spot was found
    */
   static List<Vec3> toStand(Ground ground, Vec3 from, Vec3 aim, double eyeHeight, double reach, StandTest test, int budget, int maxTests, double radius) {
      return new WalkPath(ground).searchStand(from, aim, eyeHeight, reach, test, budget, maxTests, radius);
   }

   private List<Vec3> searchStand(Vec3 from, Vec3 aim, double eyeHeight, double reach, StandTest test, int budget, int maxTests, double radius) {
      Node start = this.nearest(from, 1);
      if (start == null) {
         return List.of();
      }
      Estimate estimate = node -> {
         Vec3 c = node.center();
         double dx = c.x - aim.x;
         double dz = c.z - aim.z;
         return Math.max(0.0, Math.sqrt(dx * dx + dz * dz) - reach);
      };
      PriorityQueue<Visit> open = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate));
      HashMap<Node, Double> costs = new HashMap<>();
      open.add(new Visit(start, null, 0.0, estimate.of(start)));
      costs.put(start, 0.0);
      double reachSqr = reach * reach;
      int visited = 0;
      int tests = 0;
      while (!open.isEmpty() && visited < budget && tests < maxTests) {
         Visit visit = open.remove();
         if (visit.cost() > costs.get(visit.node())) {
            continue;
         }
         visited++;
         Vec3 feet = visit.node().center();
         double ex = feet.x - aim.x;
         double ey = feet.y + eyeHeight - aim.y;
         double ez = feet.z - aim.z;
         if (ex * ex + ey * ey + ez * ez <= reachSqr) {
            tests++;
            if (test.ok(feet)) {
               return this.smooth(steps(visit), from, feet);
            }
         }
         this.expand(visit, costs, open, estimate, radius, from);
      }
      return List.of();
   }

   /**
    * Moves on to the next waypoint once the current one is reached or walked past. A waypoint
    * whose height the player has already left (by jumping up a step early, or dropping down) is
    * passed once the player stands at the next waypoint or beside the stretch leading to it.
    *
    * @return the index of the waypoint now being walked to
    */
   static int advance(List<Vec3> path, int step, Vec3 position, boolean onGround) {
      while (onGround && step < path.size()
         && (reached(path, step, position)
            || step + 1 < path.size() && Math.abs(position.y - path.get(step).y) > 0.55
               && (reached(path, step + 1, position) || onNextLeg(path, step, position)))) {
         step++;
      }
      if (onGround) {
         // Already further along the route (landed a little off the planned line after a drop, or
         // cut a corner): carry on from there instead of turning back to a waypoint behind.
         for (int i = Math.min(path.size() - 1, step + 3); i > step; i--) {
            Vec3 offset = position.subtract(path.get(i));
            if (Math.abs(offset.y) <= 0.55 && offset.horizontalDistanceSqr() <= 0.36) {
               return reached(path, i, position) ? i + 1 : i;
            }
            if (onLeg(path, i - 1, position)) {
               return i;
            }
         }
      }
      return step;
   }

   /**
    * Standing on the stretch from path[from] to path[from + 1]: between its ends, within half a
    * block of its line, and at about the height the route has there.
    */
   private static boolean onLeg(List<Vec3> path, int from, Vec3 position) {
      Vec3 a = path.get(from);
      Vec3 b = path.get(from + 1);
      double dx = b.x - a.x;
      double dz = b.z - a.z;
      double length = Math.sqrt(dx * dx + dz * dz);
      if (length < 1.0E-6) {
         return false;
      }
      double along = ((position.x - a.x) * dx + (position.z - a.z) * dz) / length;
      double side = ((position.z - a.z) * dx - (position.x - a.x) * dz) / length;
      if (along <= 0.0 || along >= length || Math.abs(side) > 0.5) {
         return false;
      }
      double expected = a.y + (b.y - a.y) * along / length;
      return Math.abs(position.y - expected) <= 0.55 + 0.5 * Math.min(1.0, Math.abs(b.y - a.y));
   }

   /** Beside the stretch from path[step] to path[step + 1], past its start, at the height of either end. */
   private static boolean onNextLeg(List<Vec3> path, int step, Vec3 position) {
      Vec3 a = path.get(step);
      Vec3 b = path.get(step + 1);
      if (Math.abs(position.y - a.y) > 0.55 && Math.abs(position.y - b.y) > 0.55) {
         return false;
      }
      double dx = b.x - a.x;
      double dz = b.z - a.z;
      double length = Math.sqrt(dx * dx + dz * dz);
      if (length < 1.0E-6) {
         return false;
      }
      double along = ((position.x - a.x) * dx + (position.z - a.z) * dz) / length;
      double side = ((position.z - a.z) * dx - (position.x - a.x) * dz) / length;
      return along > 0.0 && along < length && Math.abs(side) <= 0.9;
   }

   private static boolean reached(List<Vec3> path, int step, Vec3 position) {
      Vec3 point = path.get(step);
      Vec3 offset = position.subtract(point);
      if (Math.abs(offset.y) > 0.55) {
         return false;
      }
      double distanceSqr = offset.horizontalDistanceSqr();
      if (distanceSqr <= 0.1) {
         return true;
      }
      if (step == path.size() - 1) {
         return false;
      }
      if (distanceSqr <= 0.36) {
         return true;
      }
      if (step == 0) {
         return false;
      }
      // Walked past it: beyond the waypoint along the way in, and not far off to the side.
      Vec3 in = point.subtract(path.get(step - 1));
      double length = in.horizontalDistance();
      if (length < 0.01) {
         return true;
      }
      double along = (in.x * offset.x + in.z * offset.z) / length;
      double side = (in.x * offset.z - in.z * offset.x) / length;
      return along >= 0.0 && along <= 1.5 && Math.abs(side) <= 0.9;
   }

   // ---------------------------------------------------------------- Searches

   private List<Vec3> find(Vec3 from, Vec3 target) {
      if (from.distanceToSqr(target) <= MAX_DIRECT_DISTANCE_SQUARED && this.segmentWalkable(from, target, true)) {
         return List.of(from, target);
      }
      Node start = this.nearest(from, 0);
      Node goal = this.nearest(target, 1);
      if (start == null || goal == null) {
         return List.of();
      }
      PriorityQueue<Visit> open = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate));
      HashMap<Node, Double> costs = new HashMap<>();
      open.add(new Visit(start, null, 0.0, estimate(start, goal)));
      costs.put(start, 0.0);
      int visited = 0;
      while (!open.isEmpty() && visited < MAX_VISITED) {
         Visit visit = open.remove();
         if (visit.cost() > costs.get(visit.node())) {
            continue;
         }
         visited++;
         if (visit.node().equals(goal)) {
            return this.smooth(steps(visit), from, target);
         }
         this.expand(visit, costs, open, next -> estimate(next, goal), Double.POSITIVE_INFINITY, null);
      }
      return List.of();
   }

   private List<Vec3> searchNear(Vec3 from, Vec3 target, double radius, int budget) {
      return new NearSearch(from, target, radius, budget).step(Long.MAX_VALUE);
   }

   /**
    * A path to any standing spot within {@code radius} blocks (horizontally) of {@code target},
    * searched a little per call. Gives the same path as a search run in one go.
    */
   final class NearSearch {
      private final PriorityQueue<Visit> open = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate));
      private final HashMap<Node, Double> costs = new HashMap<>();
      private final Vec3 from;
      private final Vec3 target;
      private final double radius;
      private final int budget;
      private final Node start;
      private Visit closest;
      private double closestDistance;
      private int visited;
      private List<Vec3> result;

      private NearSearch(Vec3 from, Vec3 target, double radius, int budget) {
         this.from = from;
         this.target = target;
         this.radius = radius;
         this.budget = budget;
         this.start = WalkPath.this.nearest(from, 1);
         if (this.start == null) {
            this.result = List.of();
         } else if (nearGoal(this.start, target, radius)) {
            this.result = List.of(from);
         } else {
            this.open.add(new Visit(this.start, null, 0.0, estimateNear(this.start, target, radius)));
            this.costs.put(this.start, 0.0);
            this.closestDistance = horizontal(this.start, target);
         }
      }

      /**
       * Searches on until {@code deadline} (a {@link System#nanoTime} value; {@link Long#MAX_VALUE}
       * for no limit). The path once the search is over, which is empty when there is no way on;
       * null while it needs more time.
       */
      List<Vec3> step(long deadline) {
         int popped = 0;
         while (this.result == null) {
            if (this.open.isEmpty() || this.visited >= this.budget) {
               this.result = this.closest != null && this.closestDistance < horizontal(this.start, this.target) - 3.0
                  ? WalkPath.this.smooth(steps(this.closest), this.from, this.closest.node().center())
                  : List.of();
               break;
            }
            if ((++popped & 31) == 0 && deadline != Long.MAX_VALUE && System.nanoTime() - deadline > 0L) {
               return null;
            }
            Visit visit = this.open.remove();
            if (visit.cost() > this.costs.get(visit.node())) {
               continue;
            }
            this.visited++;
            if (nearGoal(visit.node(), this.target, this.radius)) {
               this.result = WalkPath.this.smooth(steps(visit), this.from, visit.node().center());
               break;
            }
            double distance = horizontal(visit.node(), this.target);
            if (distance < this.closestDistance) {
               this.closestDistance = distance;
               this.closest = visit;
            }
            WalkPath.this.expand(visit, this.costs, this.open, next -> estimateNear(next, this.target, this.radius), Double.POSITIVE_INFINITY, null);
         }
         return this.result;
      }
   }

   interface Estimate {
      double of(Node node);
   }

   /** Adds the spots reachable in one move from {@code visit} to the open list. */
   private void expand(Visit visit, HashMap<Node, Double> costs, PriorityQueue<Visit> open, Estimate estimate, double radius, Vec3 origin) {
      Node node = visit.node();
      Vec3 center = node.center();
      int floorY = Mth.floor(center.y);
      for (int[] move : MOVES) {
         boolean diagonal = move[0] != 0 && move[1] != 0;
         int x = node.x() + move[0];
         int z = node.z() + move[1];
         if (origin != null) {
            double dx = x + 0.5 - origin.x;
            double dz = z + 0.5 - origin.z;
            if (dx * dx + dz * dz > radius * radius) {
               continue;
            }
         }
         for (int y = floorY - 2; y <= floorY + 1; y++) {
            Node next = this.standingNode(x, y, z);
            if (next == null) {
               continue;
            }
            Vec3 nextCenter = next.center();
            double rise = nextCenter.y - center.y;
            if (rise > MAX_STEP_UP || rise < -MAX_STEP_DOWN) {
               continue;
            }
            // Diagonally: along walkable ground, or straight down a step (the player stays on the
            // higher block until it is over the lower one, so only its body needs room on the way).
            // It is only done with ground on both sides of the diagonal, never past an open drop.
            boolean clear = !diagonal
               ? this.stepClear(center, nextCenter)
               : rise < -STEP_HEIGHT
                  ? this.stepClear(center, nextCenter) && Double.isFinite(this.footing(x + 0.5, center.y, node.z() + 0.5, false))
                     && Double.isFinite(this.footing(node.x() + 0.5, center.y, z + 0.5, false))
                  : rise <= STEP_HEIGHT && this.segmentWalkable(center, nextCenter, false);
            if (!clear) {
               continue;
            }
            double cost = visit.cost() + (diagonal ? Math.sqrt(2.0) : 1.0) + 0.65 * Math.abs(rise) + this.edgeCost(next);
            if (rise > STEP_HEIGHT) {
               cost += JUMP_COST;
            } else if (rise < -STEP_HEIGHT) {
               cost += DROP_COST;
            }
            if (cost < costs.getOrDefault(next, Double.POSITIVE_INFINITY)) {
               costs.put(next, cost);
               open.add(new Visit(next, visit, cost, cost + estimate.of(next)));
            }
         }
      }
   }

   /**
    * Spreads out from a start spot in order of walking cost, a limited number of spots per call,
    * so a big area can be searched over several ticks without a lag spike.
    */
   final class Flood {
      private final PriorityQueue<Visit> open = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate));
      private final HashMap<Node, Double> costs = new HashMap<>();
      private final Vec3 from;
      private final double radius;
      private final int maxNodes;
      private int settled;

      private Flood(Vec3 from, double radius, int maxNodes) {
         this.from = from;
         this.radius = radius;
         this.maxNodes = maxNodes;
         Node start = WalkPath.this.nearest(from, 1);
         if (start != null) {
            this.open.add(new Visit(start, null, 0.0, 0.0));
            this.costs.put(start, 0.0);
         }
      }

      /** The next spot in order of walking cost, or null once the search is over. */
      Visit next() {
         while (!this.open.isEmpty() && this.settled < this.maxNodes) {
            Visit visit = this.open.remove();
            if (visit.cost() > this.costs.get(visit.node())) {
               continue;
            }
            this.settled++;
            WalkPath.this.expand(visit, this.costs, this.open, node -> 0.0, this.radius, this.from);
            return visit;
         }
         return null;
      }

      /** The straightened walking route to a spot this search returned. */
      List<Vec3> pathTo(Visit visit) {
         return WalkPath.this.smooth(steps(visit), this.from, visit.node().center());
      }

      int settled() {
         return this.settled;
      }
   }

   private static boolean nearGoal(Node node, Vec3 target, double radius) {
      Vec3 center = node.center();
      return horizontal(node, target) <= radius && Math.abs(center.y - target.y) <= 1.6;
   }

   private static double horizontal(Node node, Vec3 target) {
      Vec3 center = node.center();
      double dx = center.x - target.x;
      double dz = center.z - target.z;
      return Math.sqrt(dx * dx + dz * dz);
   }

   private static double estimateNear(Node node, Vec3 target, double radius) {
      double dx = Math.abs(node.center().x - target.x);
      double dz = Math.abs(node.center().z - target.z);
      double octile = Math.max(dx, dz) + (Math.sqrt(2.0) - 1.0) * Math.min(dx, dz);
      return Math.max(0.0, octile - radius);
   }

   private static double estimate(Node node, Node goal) {
      int dx = Math.abs(node.x() - goal.x());
      int dz = Math.abs(node.z() - goal.z());
      return Math.max(dx, dz) + (Math.sqrt(2.0) - 1.0) * Math.min(dx, dz) + 0.65 * Math.abs(node.height() - goal.height()) / 16.0;
   }

   // ---------------------------------------------------------------- Terrain checks

   /** Extra cost for standing next to a drop, water or a wall, so routes keep off edges. */
   private double edgeCost(Node node) {
      Double known = this.edgeCosts.get(node);
      if (known != null) {
         return known;
      }
      Vec3 center = node.center();
      int floorY = Mth.floor(center.y);
      double cost = 0.0;
      for (int[] side : SIDES) {
         boolean walkable = false;
         for (int y = floorY - 2; y <= floorY + 1 && !walkable; y++) {
            Node other = this.standingNode(node.x() + side[0], y, node.z() + side[1]);
            if (other != null) {
               double rise = other.center().y - center.y;
               walkable = rise <= MAX_STEP_UP && rise >= -MAX_STEP_DOWN;
            }
         }
         if (!walkable) {
            cost += EDGE_COST;
         }
      }
      this.edgeCosts.put(node, cost);
      return cost;
   }

   private boolean stepClear(Vec3 from, Vec3 to) {
      for (int i = 1; i < 4; i++) {
         double t = i / 4.0;
         if (!this.ground.clear(Mth.lerp(t, from.x, to.x), Math.max(from.y, to.y), Mth.lerp(t, from.z, to.z))) {
            return false;
         }
      }
      return true;
   }

   /**
    * Whether a person can walk straight from {@code from} to {@code to} without jumping: there is
    * ground all the way, rises are no higher than a stair, nothing blocks the body and no corner
    * is clipped. With {@code margin}, the line must also keep clear of drops and water at the sides.
    */
   private boolean segmentWalkable(Vec3 from, Vec3 to, boolean margin) {
      double dx = to.x - from.x;
      double dz = to.z - from.z;
      double distance = Math.sqrt(dx * dx + dz * dz);
      if (distance < 1.0E-6) {
         return Math.abs(to.y - from.y) <= STEP_HEIGHT;
      }
      double sideX = -dz / distance * SHORTCUT_MARGIN;
      double sideZ = dx / distance * SHORTCUT_MARGIN;
      int samples = Math.max(1, (int)Math.ceil(distance * 4.0));
      double y = from.y;
      int cellX = Mth.floor(from.x);
      int cellZ = Mth.floor(from.z);
      for (int i = 1; i <= samples; i++) {
         double t = (double)i / samples;
         double x = from.x + dx * t;
         double z = from.z + dz * t;
         double footing = this.footing(x, y, z, true);
         if (!Double.isFinite(footing) || footing - y > STEP_HEIGHT) {
            return false;
         }
         int nextX = Mth.floor(x);
         int nextZ = Mth.floor(z);
         if (nextX != cellX && nextZ != cellZ
            && (!Double.isFinite(this.footing(nextX + 0.5, y, cellZ + 0.5, true)) || !Double.isFinite(this.footing(cellX + 0.5, y, nextZ + 0.5, true)))) {
            return false;
         }
         if (margin && (!Double.isFinite(this.footing(x + sideX, y, z + sideZ, false)) || !Double.isFinite(this.footing(x - sideX, y, z - sideZ, false)))) {
            return false;
         }
         y = footing;
         cellX = nextX;
         cellZ = nextZ;
      }
      return Math.abs(y - to.y) <= 0.07;
   }

   /** The highest ground under (x, z) that a player at height y can step onto or drop to. */
   private double footing(double x, double y, double z, boolean needRoom) {
      int blockX = Mth.floor(x);
      int blockZ = Mth.floor(z);
      for (int blockY = Mth.floor(y + STEP_HEIGHT); blockY >= Mth.floor(y - MAX_STEP_DOWN) - 1; blockY--) {
         double surface = this.ground.surface(blockX, blockY, blockZ);
         if (Double.isFinite(surface) && surface <= y + STEP_HEIGHT + 1.0E-3 && surface >= y - MAX_STEP_DOWN) {
            if (!needRoom || this.ground.clear(x, surface, z)) {
               return surface;
            }
         }
      }
      return Double.NaN;
   }

   /** Straightens a block-by-block route into as few straight stretches as possible. */
   private List<Vec3> smooth(List<Vec3> nodes, Vec3 from, Vec3 to) {
      List<Vec3> points = new ArrayList<>(nodes);
      if (points.size() > 1 && this.segmentWalkable(from, points.get(1), false)) {
         points.set(0, from);
      }
      if (points.getLast().distanceToSqr(to) > 0.01 && this.segmentWalkable(points.getLast(), to, false)) {
         points.add(to);
      }
      List<Vec3> out = new ArrayList<>();
      int i = 0;
      while (i < points.size()) {
         out.add(points.get(i));
         int j = Math.min(i + MAX_SHORTCUT_NODES, points.size() - 1);
         while (j > i + 1 && !this.segmentWalkable(points.get(i), points.get(j), true)) {
            j--;
         }
         i = Math.max(i + 1, j);
      }
      return out;
   }

   private Node nearest(Vec3 position, int radius) {
      Node best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      int x0 = Mth.floor(position.x);
      int y0 = Mth.floor(position.y);
      int z0 = Mth.floor(position.z);
      for (int x = x0 - radius; x <= x0 + radius; x++) {
         for (int z = z0 - radius; z <= z0 + radius; z++) {
            for (int y = y0 - 2; y <= y0; y++) {
               Node node = this.standingNode(x, y, z);
               if (node != null) {
                  Vec3 center = node.center();
                  double distance = center.distanceToSqr(position);
                  if (Math.abs(center.y - position.y) <= MAX_STEP_UP && distance < bestDistance) {
                     bestDistance = distance;
                     best = node;
                  }
               }
            }
         }
      }
      return best;
   }

   /** The spot on top of block (x, y, z) if a player fits there, else null. Cached per search. */
   private Node standingNode(int x, int y, int z) {
      long key = ((long)(x & 0x3FFFFFF) << 38) | ((long)(z & 0x3FFFFFF) << 12) | (y & 0xFFF);
      Node known = this.standing.get(key);
      if (known != null) {
         return known == NO_NODE ? null : known;
      }
      Node node = null;
      double surface = this.ground.surface(x, y, z);
      if (Double.isFinite(surface)) {
         Node candidate = new Node(x, (int)Math.ceil(surface * 16.0), z);
         Vec3 center = candidate.center();
         if (this.ground.clear(center.x, center.y, center.z)) {
            node = candidate;
         }
      }
      this.standing.put(key, node == null ? NO_NODE : node);
      return node;
   }

   /** Holds a fluid, or hurts or traps a player (see {@link #hazard}). */
   public static boolean unsafe(BlockState state) {
      return !state.getFluidState().isEmpty() || hazard(state);
   }

   /** Blocks that hurt or trap a player standing on or in them. */
   public static boolean hazard(BlockState state) {
      return state.is(Blocks.CACTUS)
         || state.is(Blocks.FIRE)
         || state.is(Blocks.SOUL_FIRE)
         || state.is(Blocks.MAGMA_BLOCK)
         || state.is(Blocks.CAMPFIRE)
         || state.is(Blocks.SOUL_CAMPFIRE)
         || state.is(Blocks.POWDER_SNOW)
         || state.is(Blocks.SWEET_BERRY_BUSH);
   }

   private static List<Vec3> steps(Visit last) {
      List<Vec3> points = new ArrayList<>();
      for (Visit visit = last; visit != null; visit = visit.previous()) {
         points.add(visit.node().center());
      }
      Collections.reverse(points);
      return points;
   }

   public interface Ground {
      /** Top of the block at (x, y, z) if a player could stand on it, else NaN. */
      double surface(int x, int y, int z);

      /** Whether a player standing with feet at (x, y, z) collides with nothing. */
      boolean clear(double x, double y, double z);
   }

   record Node(int x, int height, int z) {
      Vec3 center() {
         return new Vec3(this.x + 0.5, this.height / 16.0, this.z + 0.5);
      }
   }

   record Visit(Node node, Visit previous, double cost, double estimate) {
   }

   private record WorldGround(ClientLevel level, LocalPlayer player) implements WalkPath.Ground {
      @Override
      public double surface(int x, int y, int z) {
         if (!this.level.hasChunk(x >> 4, z >> 4)) {
            return Double.NaN;
         }
         BlockPos pos = new BlockPos(x, y, z);
         BlockState state = this.level.getBlockState(pos);
         // The block stood on may hold water (a waterlogged slab); where the feet go may not.
         if (WalkPath.hazard(state) || WalkPath.unsafe(this.level.getBlockState(pos.above()))) {
            return Double.NaN;
         }
         VoxelShape shape = state.getCollisionShape(this.level, pos);
         if (shape.isEmpty()) {
            return Double.NaN;
         }
         double top = shape.max(Axis.Y);
         FluidState fluid = state.getFluidState();
         // Waterlogged: dry footing only when its top is above the water in it (a top slab or stairs
         // upside down, not a bottom slab or a chest), the way the game decides who is in water.
         if (!fluid.isEmpty() && fluid.getHeight(this.level, pos) > top - 1.0E-3) {
            return Double.NaN;
         }
         return y + top;
      }

      @Override
      public boolean clear(double x, double y, double z) {
         double half = this.player.getBbWidth() / 2.0;
         return this.level.noCollision(this.player, new AABB(x - half, y + 0.001, z - half, x + half, y + this.player.getBbHeight(), z + half));
      }
   }
}
