package io.github.worldautofish.mine;

import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/** BASELINE COPY, DO NOT CHANGE: the mod's PathSteering as it was in 1.14.3 / 1.16.0. */
final class LegacyPathSteering {
   private static final double WALK_SPEED = 0.215;
   private static final double WALK_ACCELERATION = 0.1;
   private static final double APPROACH_GAIN = 0.32;
   private static final double CORNER_ALIGNMENT = 0.86;

   private LegacyPathSteering() {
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
