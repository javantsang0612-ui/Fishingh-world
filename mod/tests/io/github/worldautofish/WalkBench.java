package io.github.worldautofish;

import io.github.worldautofish.mine.MineSim;
import io.github.worldautofish.mine.Miner;
import io.github.worldautofish.mine.Scenario;
import io.github.worldautofish.mine.SimWorld;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * Fishing walks (to the shore, to Captain Pinkfin, back to the spot) in the offline simulator,
 * with the game's own player physics: the old keyboard-style walker ({@link Human#walk}, W only,
 * capped turning) against the route follower ({@link PathSteering#follow}) on the same routes.
 * Measures ticks to arrive, distance walked against the route's length, ticks spent moving away
 * from the route, and whether the walk arrived at all. Walking pace (no sprint) for both.
 */
public final class WalkBench {
   private static final int TIMEOUT = 20 * 60;

   record Result(boolean arrived, int ticks, double walked, double routeLength, int awayTicks, double endError) {
   }

   /** Walks one route with one walker and returns how it went. */
   static Result walk(String walker, Scenario scenario, Vec3 goal, long seed) {
      Human.RANDOM.setSeed(seed);
      Walker w = new Walker(walker, goal);
      MineSim sim = new MineSim(scenario.withTicks(TIMEOUT), w, MineSim.Pickaxe.iron());
      w.sim = sim;
      sim.run();
      return new Result(w.arrivedAt >= 0, w.arrivedAt >= 0 ? w.arrivedAt : TIMEOUT, w.walked, w.routeLength, w.away, w.endError);
   }

   /** A walk as AutoFishClient walks to Captain Pinkfin: plan once, follow, done within 0.45 blocks of the end. */
   static final class Walker implements Miner {
      final String kind;
      final Vec3 goal;
      final Human human = new Human();
      MineSim sim;
      List<Vec3> path;
      int step;
      int tick;
      int arrivedAt = -1;
      double walked;
      double routeLength;
      int away;
      double endError;
      Vec3 last;
      float pitch = 10.0F;

      Walker(String kind, Vec3 goal) {
         this.kind = kind;
         this.goal = goal;
      }

      @Override
      public String name() {
         return this.kind;
      }

      @Override
      public void setEvents(MineEvents events) {
      }

      @Override
      public void start() {
      }

      @Override
      public void tick(MineWorld world, MineBody body, MineActions actions) {
         this.tick++;
         Vec3 feet = body.position();
         if (this.path == null) {
            this.path = WalkPath.find(world.ground(), feet, this.goal);
            Vec3 prev = feet;
            for (Vec3 p : this.path) {
               this.routeLength += p.subtract(prev).horizontalDistance();
               prev = p;
            }
            this.last = feet;
            this.step = 0;
         }
         if (this.arrivedAt >= 0 || this.path.isEmpty()) {
            return;
         }
         this.walked += feet.subtract(this.last).horizontalDistance();
         Vec3 moved = feet.subtract(this.last);
         this.last = feet;
         this.step = WalkPath.advance(this.path, this.step, feet, body.onGround());
         Vec3 end = this.path.getLast();
         double toEnd = end.subtract(feet).horizontalDistance();
         if (this.step >= this.path.size() || toEnd <= 0.45 && Math.abs(end.y - feet.y) < 0.6) {
            this.arrivedAt = this.tick;
            this.endError = toEnd;
            actions.steer(Vec2.ZERO, false, false);
            return;
         }
         Vec3 target = this.path.get(this.step);
         Vec3 toTarget = target.subtract(feet);
         // Moving away from the waypoint being walked to (more than 100 degrees off), more than a block from it.
         if (moved.horizontalDistance() > 0.05 && toTarget.horizontalDistance() > 1.0
            && (moved.x * toTarget.x + moved.z * toTarget.z) / (moved.horizontalDistance() * toTarget.horizontalDistance()) < Math.cos(Math.toRadians(100))) {
            this.away++;
         }
         if (this.kind.equals("old")) {
            float[] look = {body.yaw(), body.pitch()};
            Human.LookSink sink = new Human.LookSink() {
               @Override
               public float yaw() {
                  return look[0];
               }

               @Override
               public float pitch() {
                  return look[1];
               }

               @Override
               public void set(float yaw, float pitch) {
                  look[0] = yaw;
                  look[1] = pitch;
               }
            };
            Human.Keys keys = this.human.walk(feet, body.onGround(), body.yaw(), this.path, this.step, false, sink);
            actions.look(look[0], look[1]);
            if (keys.arrived()) {
               this.arrivedAt = this.tick;
               this.endError = toEnd;
               actions.steer(Vec2.ZERO, false, false);
               return;
            }
            actions.steer(keys.moveVector(), keys.forward() || keys.jump(), keys.jump());
         } else {
            PathSteering.Drive drive = PathSteering.follow(this.path, this.step, feet, body.velocity(), body.yaw(), body.onGround());
            float error = Mth.wrapDegrees(drive.heading() - body.yaw());
            float turn = Math.abs(error) <= 1.0F ? error : Mth.clamp(error * 0.35F, -14.0F, 14.0F);
            actions.look(body.yaw() + turn, body.pitch());
            // The keys are worked out for the yaw the physics will use: the new one.
            PathSteering.Drive again = PathSteering.follow(this.path, this.step, feet, body.velocity(), body.yaw(), body.onGround());
            actions.steer(again.input(), again.walk(), again.jump());
         }
      }

      @Override
      public void teleportedUp(MineActions actions) {
      }

      @Override
      public void stopBreak(MineActions actions) {
      }

      @Override
      public boolean breaking() {
         return false;
      }

      @Override
      public BlockPos targetBlock() {
         return null;
      }

      @Override
      public List<Vec3> path() {
         return this.path;
      }

      @Override
      public int skippedCount() {
         return 0;
      }
   }

   // ---------------------------------------------------------------- Routes

   static BlockState STONE;

   static SimWorld floor() {
      SimWorld world = new SimWorld(64, 24, 64, 0.3, 1.8);
      for (int x = 0; x < 64; x++) {
         for (int z = 0; z < 64; z++) {
            world.put(x, 9, z, STONE);
         }
      }
      return world;
   }

   static void wall(SimWorld world, int x0, int z0, int x1, int z1) {
      for (int x = Math.min(x0, x1); x <= Math.max(x0, x1); x++) {
         for (int z = Math.min(z0, z1); z <= Math.max(z0, z1); z++) {
            for (int y = 10; y <= 12; y++) {
               world.put(x, y, z, STONE);
            }
         }
      }
   }

   record Route(String name, Scenario scenario, Vec3 goal) {
   }

   static Route route(String name, float yaw, Vec3 spawn, Vec3 goal, java.util.function.Consumer<SimWorld> build) {
      return new Route(name, new Scenario(name, name, 1L, TIMEOUT, seed -> {
         SimWorld world = floor();
         build.accept(world);
         return new Scenario.Layout(world, spawn, yaw, List.of());
      }), goal);
   }

   static List<Route> routes() {
      List<Route> routes = new ArrayList<>();
      routes.add(route("straight", 0.0F, new Vec3(5.5, 10, 5.5), new Vec3(5.5, 10, 45.5), w -> {
      }));
      routes.add(route("turn-behind", 0.0F, new Vec3(30.5, 10, 30.5), new Vec3(30.5, 10, 10.5), w -> {
      }));
      routes.add(route("zigzag", 0.0F, new Vec3(4.5, 10, 4.5), new Vec3(56.5, 10, 56.5), w -> {
         for (int i = 0; i < 5; i++) {
            int z = 10 + i * 10;
            if (i % 2 == 0) {
               wall(w, 0, z, 50, z);
            } else {
               wall(w, 12, z, 63, z);
            }
         }
      }));
      routes.add(route("round-a-wall", 90.0F, new Vec3(20.5, 10, 30.5), new Vec3(40.5, 10, 30.5), w -> wall(w, 30, 15, 30, 45)));
      routes.add(route("pillars", 0.0F, new Vec3(3.5, 10, 3.5), new Vec3(58.5, 10, 58.5), w -> {
         java.util.Random r = new java.util.Random(7);
         for (int i = 0; i < 160; i++) {
            int x = 6 + r.nextInt(52);
            int z = 6 + r.nextInt(52);
            wall(w, x, z, x, z);
         }
      }));
      routes.add(route("steps", 0.0F, new Vec3(10.5, 10, 4.5), new Vec3(10.5, 12, 40.5), w -> {
         for (int z = 15; z < 64; z++) {
            for (int x = 0; x < 64; x++) {
               w.put(x, 10, z, STONE);
               if (z >= 25) {
                  w.put(x, 11, z, STONE);
               }
            }
         }
         wall(w, 0, 30, 20, 30);
      }));
      routes.add(route("short-hook", 0.0F, new Vec3(10.5, 10, 10.5), new Vec3(12.5, 10, 10.5), w -> wall(w, 11, 8, 11, 10)));
      return routes;
   }

   /** The game's registries, which blocks need; once. */
   static void boot() {
      if (STONE == null) {
         net.minecraft.SharedConstants.tryDetectVersion();
         net.minecraft.server.Bootstrap.bootStrap();
         STONE = Blocks.STONE.defaultBlockState();
      }
   }

   public static void main(String[] args) {
      boot();
      int seeds = args.length > 0 ? Integer.parseInt(args[0]) : 10;
      System.out.println("Fishing walks, walking pace, " + seeds + " seeds each (the old walker turns with random noise).");
      System.out.println(String.format(Locale.ROOT, "%-13s %-4s %8s %8s %8s %8s %8s %8s", "route", "who", "arrived", "ticks", "walked", "route", "extra%", "away"));
      for (Route route : routes()) {
         for (String who : new String[]{"old", "new"}) {
            int arrived = 0;
            double ticks = 0;
            double walked = 0;
            double length = 0;
            double away = 0;
            for (int s = 0; s < seeds; s++) {
               Result r = walk(who, route.scenario(), route.goal(), 1000L + s);
               arrived += r.arrived() ? 1 : 0;
               ticks += r.ticks();
               walked += r.walked();
               length = r.routeLength();
               away += r.awayTicks();
            }
            System.out.println(String.format(Locale.ROOT, "%-13s %-4s %5d/%-2d %8.1f %8.1f %8.1f %7.1f%% %8.1f", route.name(), who, arrived, seeds,
               ticks / seeds, walked / seeds, length, 100.0 * (walked / seeds - length) / Math.max(1e-9, length), away / seeds));
         }
      }
   }
}
