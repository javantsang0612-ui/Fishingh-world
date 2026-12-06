package io.github.worldautofish;

import java.util.List;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

final class PathSteering {
   private static final double WALK_SPEED = 0.215;
   private static final double WALK_ACCELERATION = 0.1;
   private static final double APPROACH_GAIN = 0.32;
   private static final double CORNER_ALIGNMENT = 0.86;

   private PathSteering() {
   }

   static Vec2 movement(Vec3 var0, Vec3 var1, Vec3 var2, Vec3 var3, float var4) {
      Vec3 var5 = var2.subtract(var0);
      double var6 = var5.horizontalDistance();
      if (var6 < 0.01) {
         return Vec2.ZERO;
      } else {
         double var8 = 0.215;
         if (Math.abs(var5.y) <= 0.55 && (var3 == null || needsBraking(var5, var2, var3))) {
            var8 = Math.min(var8, var6 * 0.32);
         }

         double var10 = var5.x * var8 / var6 - var1.x;
         double var12 = var5.z * var8 / var6 - var1.z;
         double var14 = 1.0 / Math.max(0.1, Math.hypot(var10, var12));
         double var16 = Math.toRadians(var4);
         double var18 = Math.cos(var16);
         double var20 = Math.sin(var16);
         return new Vec2((float)((var10 * var18 + var12 * var20) * var14), (float)((var12 * var18 - var10 * var20) * var14));
      }
   }

   /** Steady walking speed on stone, blocks per tick (vanilla, measured in the mine simulator). */
   static final double WALK = 0.2158;
   /** Most a tick's movement keys can change the speed (0.1 acceleration x the 0.98 input scale). */
   private static final double ACCELERATION = 0.098;
   /** How far ahead along the route the follower steers (blocks). */
   private static final double LOOKAHEAD = 0.9;
   /** Speed per block still to go on the last stretch: brakes smoothly instead of stopping hard or overshooting. */
   private static final double END_GAIN = 0.42;
   private static final double MIN_END_SPEED = 0.035;

   /** One tick of keys for following a route, and the direction the walk is heading (yaw, degrees). */
   record Drive(Vec2 input, boolean walk, boolean jump, float heading, double toEnd) {
   }

   /**
    * Keys for one tick of walking a route smoothly (the F7 miner). Instead of walking at each
    * waypoint in turn, it steers at a point {@link #LOOKAHEAD} ahead along the route ("pure
    * pursuit"), so it eases around corners and back onto the line instead of zig-zagging; it only
    * slows for sharp corners, and on the last stretch its speed falls with the distance left, so
    * it comes to rest on the end point. Waypoints where the route goes up or down (a jump, a drop)
    * are walked to directly, never cut. The keys are worked out from the speed wanted next tick
    * minus the current one, as the game moves the player, so the player can move in any direction
    * whichever way it faces.
    *
    * @param step the waypoint being walked to ({@link WalkPath#advance})
    */
   /**
    * Movement input that stops the player where it is (as tapping the opposite key would): used
    * when the walk ends because the block can be mined from here, so the slide after releasing the
    * keys does not carry the player on (or off a ledge) while it mines. None when already still.
    */
   static Drive brake(Vec3 velocity, float yaw) {
      double ax = -velocity.x;
      double az = -velocity.z;
      double length = Math.hypot(ax, az);
      if (length < 0.005) {
         return new Drive(Vec2.ZERO, false, false, yaw, 0.0);
      }
      double scale = 1.0 / Math.max(ACCELERATION, length);
      double radians = Math.toRadians(yaw);
      double cos = Math.cos(radians);
      double sin = Math.sin(radians);
      Vec2 input = new Vec2((float)((ax * cos + az * sin) * scale), (float)((az * cos - ax * sin) * scale));
      return new Drive(input, true, false, yaw, 0.0);
   }

   static Drive follow(List<Vec3> path, int step, Vec3 position, Vec3 velocity, float yaw, boolean onGround) {
      Vec3 b = path.get(step);
      boolean last = step == path.size() - 1;
      Vec3 a = step > 0 ? path.get(step - 1) : null;
      double qx = position.x;
      double qz = position.z;
      double abx = 0.0;
      double abz = 0.0;
      double abLength = 0.0;
      if (a != null) {
         abx = b.x - a.x;
         abz = b.z - a.z;
         abLength = Math.sqrt(abx * abx + abz * abz);
      }
      if (abLength > 1.0E-3) {
         // The closest point of the current stretch.
         double t = Mth.clamp(((position.x - a.x) * abx + (position.z - a.z) * abz) / (abLength * abLength), 0.0, 1.0);
         qx = a.x + abx * t;
         qz = a.z + abz * t;
      }
      double remainX = b.x - qx;
      double remainZ = b.z - qz;
      double remain = Math.sqrt(remainX * remainX + remainZ * remainZ);
      double toB = Math.hypot(b.x - position.x, b.z - position.z);
      Vec3 c = last ? null : path.get(step + 1);
      boolean levelAtB = c != null && Math.abs(c.y - b.y) <= 0.55 && Math.abs(b.y - position.y) <= 0.55;
      double carrotX;
      double carrotZ;
      double cornerCos = 1.0;
      double nextLength = 0.0;
      if (c != null) {
         double bcx = c.x - b.x;
         double bcz = c.z - b.z;
         nextLength = Math.sqrt(bcx * bcx + bcz * bcz);
         double inX = abLength > 1.0E-3 ? abx / abLength : (toB > 1.0E-3 ? (b.x - position.x) / toB : 0.0);
         double inZ = abLength > 1.0E-3 ? abz / abLength : (toB > 1.0E-3 ? (b.z - position.z) / toB : 0.0);
         if (nextLength > 1.0E-3) {
            cornerCos = (inX * bcx + inZ * bcz) / nextLength;
         }
      }
      // In the air over the waypoint (dropping down onto it, or jumping across a pit): steer on
      // along the next stretch, so the walk carries on when the feet land instead of stopping over it.
      boolean dropping = !onGround && c != null && nextLength > 1.0E-3 && position.y - b.y > 0.2 && toB < 0.9;
      // Straight on over a ledge (the next stretch drops a block without turning): no need to stop at its edge.
      boolean dropAhead = c != null && b.y - c.y > 0.5 && Math.abs(b.y - position.y) <= 0.55 && cornerCos > 0.9;
      if (dropping) {
         double extra = Math.min(LOOKAHEAD, nextLength);
         carrotX = b.x + (c.x - b.x) / nextLength * extra;
         carrotZ = b.z + (c.z - b.z) / nextLength * extra;
      } else if (remain >= LOOKAHEAD || c == null || !levelAtB && !dropAhead || nextLength < 1.0E-3 || cornerCos < -0.2) {
         // Along the current stretch (or straight at its end).
         double along = Math.min(LOOKAHEAD, remain);
         if (remain > 1.0E-3) {
            carrotX = qx + remainX / remain * along;
            carrotZ = qz + remainZ / remain * along;
         } else {
            carrotX = b.x;
            carrotZ = b.z;
         }
      } else {
         // Into the next stretch: eases round the corner.
         double extra = Math.min(LOOKAHEAD - remain, nextLength);
         carrotX = b.x + (c.x - b.x) / nextLength * extra;
         carrotZ = b.z + (c.z - b.z) / nextLength * extra;
      }
      double toCarrotX = carrotX - position.x;
      double toCarrotZ = carrotZ - position.z;
      double toCarrot = Math.sqrt(toCarrotX * toCarrotX + toCarrotZ * toCarrotZ);

      double toEnd = toB;
      for (int i = step + 1; i < path.size(); i++) {
         toEnd += path.get(i).subtract(path.get(i - 1)).horizontalDistance();
      }
      double speed = WALK;
      if (last) {
         speed = Math.min(speed, Math.max(MIN_END_SPEED, toB * END_GAIN));
         if (onGround && position.y - b.y > 0.5) {
            // The route ends a block down: walk off the edge at a pace, then brake below.
            speed = Math.max(speed, 0.1);
         }
      } else if (levelAtB && cornerCos < 0.5 && toB < 1.2) {
         // A sharp corner: round it at a walking pace that the next stretch can take.
         speed = Math.min(speed, 0.11 + 0.1 * Math.max(0.0, cornerCos + 0.5) + toB * 0.08);
      }
      boolean climb = b.y - position.y > 0.6;
      if (climb) {
         speed = WALK;
      }
      // A one-block pit straight ahead with the route coming back up after it: jump across.
      boolean leap = onGround && c != null && nextLength > 1.0E-3 && position.y - b.y > 0.5 && c.y - position.y > -0.05
         && c.y - position.y < 0.55 && cornerCos > 0.7 && toB < 0.9 && nextLength < 1.5;
      if (leap) {
         double extra = Math.min(LOOKAHEAD, nextLength);
         toCarrotX = b.x + (c.x - b.x) / nextLength * extra - position.x;
         toCarrotZ = b.z + (c.z - b.z) / nextLength * extra - position.z;
         toCarrot = Math.sqrt(toCarrotX * toCarrotX + toCarrotZ * toCarrotZ);
         speed = WALK;
      }
      if (toCarrot < 0.01 || last && toB < 0.06) {
         return new Drive(Vec2.ZERO, false, false, yaw, toEnd);
      }
      double wantX = toCarrotX / toCarrot * speed;
      double wantZ = toCarrotZ / toCarrot * speed;
      double ax = wantX - velocity.x;
      double az = wantZ - velocity.z;
      double scale = 1.0 / Math.max(ACCELERATION, Math.hypot(ax, az));
      double radians = Math.toRadians(yaw);
      double cos = Math.cos(radians);
      double sin = Math.sin(radians);
      Vec2 input = new Vec2((float)((ax * cos + az * sin) * scale), (float)((az * cos - ax * sin) * scale));
      boolean walk = input.lengthSquared() > 1.0E-4F;
      boolean jump = walk && onGround && (climb && toB < 1.5 || leap);
      float heading = (float)Math.toDegrees(Math.atan2(-toCarrotX, toCarrotZ));
      return new Drive(input, walk, jump, heading, toEnd);
   }

   private static boolean needsBraking(Vec3 var0, Vec3 var1, Vec3 var2) {
      Vec3 var3 = var2.subtract(var1);
      double var4 = var0.horizontalDistance() * var3.horizontalDistance();
      return var4 < 0.01 || Math.abs(var3.y) > 0.55 || (var0.x * var3.x + var0.z * var3.z) / var4 < 0.86;
   }

   static final class Progress {
      private static final int MAX_STALLED_TICKS = 36;
      private static final double MIN_ADVANCE = 0.015;
      private int step = -1;
      private double bestDistance;
      private int stalledTicks;

      boolean stalled(int var1, double var2) {
         if (var1 == this.step && !(var2 <= this.bestDistance - 0.015)) {
            return ++this.stalledTicks >= 36;
         } else {
            this.step = var1;
            this.bestDistance = var2;
            this.stalledTicks = 0;
            return false;
         }
      }

      /** A tick that must not count toward a stall, nor forget the count so far. Call before stalled(). */
      void hold() {
         if (this.stalledTicks > 0) {
            this.stalledTicks--;
         }
      }

      void reset() {
         this.step = -1;
         this.stalledTicks = 0;
      }
   }
}
