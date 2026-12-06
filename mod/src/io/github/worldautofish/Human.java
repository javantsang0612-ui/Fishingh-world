package io.github.worldautofish;

import java.util.List;
import java.util.Random;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * Walking and looking the way a person at a keyboard and mouse does.
 *
 * <p>Movement uses whole key presses only (W, plus jump and sprint), never fractional or
 * sideways input. The camera turns with an easing curve and a small, slowly drifting wobble;
 * the player stops and turns on the spot before sharp corners instead of sliding round them,
 * and sprints only on long straight stretches.
 */
final class Human {
   static final Random RANDOM = new Random();

   /** Above this yaw error (degrees) W is released and the player turns on the spot. */
   private static final float TURN_IN_PLACE = 45.0F;
   /** Most the camera turns in one tick (degrees). */
   private static final float MAX_TURN = 24.0F;
   /** Release W this close (blocks) to the final point, and let momentum finish. */
   private static final double STOP_DISTANCE = 0.45;
   /** Sprint only with this much straight path left (blocks). */
   private static final double SPRINT_MIN_STRAIGHT = 6.0;
   /** How far ahead on the route (blocks) the player steers toward. */
   private static final double LOOK_AHEAD = 1.3;
   /** Slow down this far (blocks) before a turn that sits where the route lands a step lower. */
   private static final double SLOW_BEFORE_TURN = 2.0;

   private float wobblePhase = RANDOM.nextFloat() * 6.28F;
   private float wobbleSpeed = 0.05F + RANDOM.nextFloat() * 0.04F;
   private float pitchOffset = RANDOM.nextFloat() * 6.0F - 3.0F;
   private int pitchChange;
   /** Alternates while W is tapped rather than held. */
   private boolean tap;

   /** One tick of keyboard input: forward/jump/sprint presses and whether we are done. */
   record Keys(boolean forward, boolean jump, boolean sprint, boolean arrived, Vec2 moveVector) {
      static final Keys NONE = new Keys(false, false, false, false, Vec2.ZERO);
   }

   /** The new camera angles for this tick. */
   record Look(float yaw, float pitch) {
   }

   /**
    * Turns toward the waypoint and decides which keys are held.
    *
    * @param path waypoints, as feet positions
    * @param step index of the waypoint being walked to
    */
   Keys walk(Vec3 position, boolean onGround, float yaw, List<Vec3> path, int step, boolean canSprint, LookSink look) {
      Vec3 target = path.get(step);
      boolean last = step == path.size() - 1;
      Vec3 toTarget = target.subtract(position);
      double distance = toTarget.horizontalDistance();

      if (last && distance <= STOP_DISTANCE) {
         look.set(yaw, this.walkingPitch(look.pitch()));
         return new Keys(false, false, false, true, Vec2.ZERO);
      }

      // Steer toward a point a little way ahead on the route, the way people look ahead and
      // round corners smoothly instead of walking to each corner and turning there.
      Vec3 aimPoint = last && distance < LOOK_AHEAD ? target : lookAhead(path, step, position, LOOK_AHEAD);
      Vec3 toAim = aimPoint.subtract(position);
      float wanted = (float)Math.toDegrees(Math.atan2(-toAim.x, toAim.z));
      if (!onGround && target.y <= position.y + 0.1 || toAim.horizontalDistance() < 0.3) {
         // Dropping down a step, or right on top of the point: keep the heading, as a person does,
         // instead of swinging round to a point that is passing underfoot.
         wanted = yaw;
      }
      float error = Mth.wrapDegrees(wanted - yaw);
      float newYaw = yaw + turnStep(error) + this.wobble();
      look.set(newYaw, this.walkingPitch(look.pitch()));

      float remaining = Math.abs(Mth.wrapDegrees(wanted - newYaw));
      boolean forward = remaining < TURN_IN_PLACE;
      if (forward && !last && target.y <= position.y + 0.1) {
         if (landsOnTurn(path, step, position)) {
            // The route turns right where it lands a step lower: take it slowly (tap W, and let go
            // in the air), or the momentum carries the player past the turn and off the step.
            this.tap = !this.tap;
            forward = onGround && this.tap;
         } else if (!onGround && cornerAtStep(path, step, position)) {
            forward = false;
         }
      }
      boolean jump = forward && onGround && needsJump(path, step, position);

      double straight = distance + straightAfter(path, step);
      boolean sprint = canSprint && forward && !jump && remaining < 8.0F && straight > SPRINT_MIN_STRAIGHT;
      return new Keys(forward, jump, sprint, false, forward ? new Vec2(0.0F, 1.0F) : Vec2.ZERO);
   }

   /** The point {@code ahead} blocks further along the route than where the player is. */
   static Vec3 lookAhead(List<Vec3> path, int step, Vec3 position, double ahead) {
      Vec3 from = step > 0 ? path.get(step - 1) : position;
      Vec3 to = path.get(step);
      double dx = to.x - from.x;
      double dz = to.z - from.z;
      double lengthSqr = dx * dx + dz * dz;
      double t = lengthSqr < 1.0E-6 ? 1.0 : Mth.clamp(((position.x - from.x) * dx + (position.z - from.z) * dz) / lengthSqr, 0.0, 1.0);
      Vec3 point = from.lerp(to, t);
      double left = ahead;
      int index = step;
      while (true) {
         Vec3 next = path.get(index);
         double length = next.subtract(point).horizontalDistance();
         if (length >= left) {
            return point.lerp(next, left / length);
         }
         left -= length;
         point = next;
         if (++index >= path.size()) {
            return path.getLast();
         }
         if (cornerAtStep(path, index - 1, position)) {
            // Walk right up to a corner where the route steps down or up; cutting it would drop the
            // player off the side of the step.
            return point;
         }
      }
   }

   /** Whether the route turns at waypoint {@code at} while going down or up a block there. */
   private static boolean cornerAtStep(List<Vec3> path, int at, Vec3 position) {
      Vec3 in = path.get(at).subtract(at > 0 ? path.get(at - 1) : position);
      Vec3 out = path.get(at + 1).subtract(path.get(at));
      if (Math.abs(in.y) <= 0.6 && Math.abs(out.y) <= 0.6) {
         return false;
      }
      double lengths = in.horizontalDistance() * out.horizontalDistance();
      return lengths > 1.0E-6 && (in.x * out.x + in.z * out.z) / lengths < 0.94;
   }

   /** Whether the route, within two blocks and with only steps down on the way, lands a step lower and turns there. */
   private static boolean landsOnTurn(List<Vec3> path, int step, Vec3 position) {
      Vec3 from = position;
      double travelled = 0.0;
      for (int i = step; i + 1 < path.size() && i < step + 4; i++) {
         Vec3 to = path.get(i);
         travelled += to.subtract(from).horizontalDistance();
         if (travelled > SLOW_BEFORE_TURN || to.y > from.y + 0.1) {
            return false;
         }
         double before = i > 0 ? path.get(i - 1).y : position.y;
         if (before - to.y > 0.6 && cornerAtStep(path, i, position)) {
            return true;
         }
         from = to;
      }
      return false;
   }

   /** A waypoint just ahead is a block higher: jump now. */
   private static boolean needsJump(List<Vec3> path, int step, Vec3 position) {
      for (int i = step; i < Math.min(path.size(), step + 3); i++) {
         Vec3 offset = path.get(i).subtract(position);
         if (offset.y > 0.6) {
            return offset.horizontalDistance() < 1.6;
         }
         if (offset.horizontalDistance() > 2.0) {
            return false;
         }
      }
      return false;
   }

   /** Turns the camera toward a yaw and pitch; true once it is there. */
   static boolean turnTo(LookSink look, float yaw, float pitch) {
      float yawError = Mth.wrapDegrees(yaw - look.yaw());
      float pitchError = pitch - look.pitch();
      float pitchStep = Math.abs(pitchError) <= 1.0F ? pitchError : Mth.clamp(pitchError * 0.35F, -12.0F, 12.0F);
      look.set(look.yaw() + turnStep(yawError), look.pitch() + pitchStep);
      return Math.abs(yawError) <= 1.5F && Math.abs(pitchError) <= 1.5F;
   }

   /** Yaw and pitch from an eye position toward a point. */
   static Look lookAt(Vec3 eye, Vec3 point) {
      Vec3 d = point.subtract(eye);
      float yaw = (float)Math.toDegrees(Math.atan2(-d.x, d.z));
      float pitch = (float)-Math.toDegrees(Math.atan2(d.y, d.horizontalDistance()));
      return new Look(yaw, Mth.clamp(pitch, -90.0F, 90.0F));
   }

   /** A pause of a person's reaction time, in ticks. */
   static int reaction(int min, int max) {
      return min + RANDOM.nextInt(Math.max(1, max - min + 1));
   }

   private static float turnStep(float error) {
      if (Math.abs(error) <= 1.0F) {
         return error;
      }
      // Fast when far off, easing in as it lines up, with a little natural overshoot noise.
      float step = error * (0.32F + RANDOM.nextFloat() * 0.1F);
      return Mth.clamp(step, -MAX_TURN, MAX_TURN);
   }

   private float wobble() {
      this.wobblePhase += this.wobbleSpeed;
      if (RANDOM.nextInt(80) == 0) {
         this.wobbleSpeed = 0.04F + RANDOM.nextFloat() * 0.06F;
      }
      return (float)Math.sin(this.wobblePhase) * 0.35F;
   }

   /** Players walk looking a bit below the horizon, and the angle drifts now and then. */
   private float walkingPitch(float pitch) {
      if (--this.pitchChange <= 0) {
         this.pitchChange = 30 + RANDOM.nextInt(60);
         this.pitchOffset = RANDOM.nextFloat() * 10.0F - 5.0F;
      }
      float wanted = 14.0F + this.pitchOffset;
      return Mth.approach(pitch, wanted, 1.5F + RANDOM.nextFloat() * 1.5F);
   }

   /** How far the path keeps going nearly straight after this waypoint. */
   private static double straightAfter(List<Vec3> path, int step) {
      double length = 0.0;
      for (int i = step; i + 1 < path.size(); i++) {
         Vec3 a = path.get(i);
         Vec3 b = path.get(i + 1);
         Vec3 prev = i > 0 ? path.get(i - 1) : null;
         if (prev != null) {
            Vec3 in = a.subtract(prev);
            Vec3 out = b.subtract(a);
            double dot = (in.x * out.x + in.z * out.z) / Math.max(1.0E-6, in.horizontalDistance() * out.horizontalDistance());
            if (dot < 0.94 || Math.abs(out.y) > 0.6) {
               break;
            }
         }
         length += b.subtract(a).horizontalDistance();
      }
      return length;
   }

   /** Where the new camera angles go. */
   interface LookSink {
      float yaw();

      float pitch();

      void set(float yaw, float pitch);
   }
}
