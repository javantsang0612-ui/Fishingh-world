package io.github.worldautofish;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.ClipContext.Block;
import net.minecraft.world.level.ClipContext.Fluid;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult.Type;

final class CoalMinePlanner {
   private static final int SCAN_RADIUS = 12;
   private static final int MAX_ROUTE_ATTEMPTS = 12;
   private static final Direction[] FACES = Direction.values();

   private CoalMinePlanner() {
   }

   static boolean hasPickaxe(ItemStack var0) {
      BlockState var1 = Blocks.COAL_ORE.defaultBlockState();
      return var0.is(var0x -> var0x.is(ItemTags.PICKAXES)) || var0.getDestroySpeed(var1) > 1.0F && var0.isCorrectToolForDrops(var1);
   }

   static boolean isCoal(BlockState var0) {
      return var0.is(Blocks.COAL_ORE) || var0.is(Blocks.DEEPSLATE_COAL_ORE);
   }

   static CoalMinePlanner.Target find(ClientLevel var0, LocalPlayer var1, Set<BlockPos> var2) {
      ArrayList<BlockPos> var3 = new ArrayList<>();
      BlockPos var4 = var1.blockPosition();

      for (BlockPos var6 : BlockPos.betweenClosed(var4.offset(-12, -6, -12), var4.offset(12, 6, 12))) {
         if (var0.hasChunk(var6.getX() >> 4, var6.getZ() >> 4) && !var2.contains(var6) && isCoal(var0.getBlockState(var6)) && hasExposedFace(var0, var6)) {
            var3.add(var6.immutable());
         }
      }

      Vec3 var10 = var1.getEyePosition();
      var3.sort(Comparator.comparingDouble(var1x -> var10.distanceToSqr(Vec3.atCenterOf(var1x))));
      ArrayList<BlockPos> var11 = new ArrayList<>();

      for (BlockPos var8 : var3) {
         BlockHitResult var9 = visibleHit(var0, var1, var10, var8);
         if (var9 != null) {
            if (withinReach(var1, var10, var9, 0.0) && !supportsPlayer(var1.position(), var1.getBbWidth() / 2.0F, var8)) {
               return new CoalMinePlanner.Target(var8, List.of());
            }

            if (var1.onGround() && var11.size() < 12) {
               var11.add(var8);
            }
         }
      }

      for (BlockPos var13 : var11) {
         List<Vec3> var14 = approach(var0, var1, var13);
         if (!var14.isEmpty()) {
            return new CoalMinePlanner.Target(var13, var14);
         }
      }

      return null;
   }

   static List<Vec3> approach(ClientLevel var0, LocalPlayer var1, BlockPos var2) {
      WalkPath.Ground var3 = WalkPath.ground(var0, var1);
      ArrayList<Vec3> var4 = new ArrayList<>();
      int var5 = Mth.ceil(Math.min(var1.blockInteractionRange(), 6.0));

      for (int var6 = -var5; var6 <= var5; var6++) {
         for (int var7 = -var5; var7 <= var5; var7++) {
            int var8 = var2.getX() + var7;
            int var9 = var2.getZ() + var6;

            for (int var10 = var2.getY() - 3; var10 <= var2.getY() + 1; var10++) {
               double var11 = var3.surface(var8, var10, var9);
               if (Double.isFinite(var11)) {
                  Vec3 var13 = new Vec3(var8 + 0.5, var11, var9 + 0.5);
                  if (var3.clear(var13.x, var13.y, var13.z) && !supportsPlayer(var13, var1.getBbWidth() / 2.0F, var2)) {
                     Vec3 var14 = var13.add(0.0, var1.getEyeHeight(), 0.0);
                     if (!(var14.distanceToSqr(Vec3.atCenterOf(var2)) > Math.pow(var1.blockInteractionRange() + 0.5, 2.0))) {
                        BlockHitResult var15 = visibleHit(var0, var1, var14, var2);
                        if (var15 != null && withinReach(var1, var14, var15, 0.35)) {
                           var4.add(var13);
                        }
                     }
                  }
               }
            }
         }
      }

      var4.sort(Comparator.comparingDouble(var1.position()::distanceToSqr));

      for (int var16 = 0; var16 < Math.min(var4.size(), 6); var16++) {
         Vec3 var17 = (Vec3)var4.get(var16);
         List var18 = WalkPath.find(var3, var1.position(), var17);
         if (!var18.isEmpty() && ((Vec3)var18.getLast()).distanceToSqr(var17) <= 0.16) {
            return var18;
         }
      }

      return List.of();
   }

   static boolean supportsPlayer(Vec3 var0, double var1, BlockPos var3) {
      double var4 = var0.y - var3.getY() - 1.0;
      return var4 >= -0.28
         && var4 <= 1.25
         && var0.x + var1 > var3.getX()
         && var0.x - var1 < var3.getX() + 1
         && var0.z + var1 > var3.getZ()
         && var0.z - var1 < var3.getZ() + 1;
   }

   static BlockHitResult visibleHit(ClientLevel var0, LocalPlayer var1, Vec3 var2, BlockPos var3) {
      Vec3 var4 = Vec3.atCenterOf(var3);
      BlockHitResult var5 = rayHits(var0, var1, var2, var4, var3);
      if (var5 != null) {
         return var5;
      } else {
         for (Direction var9 : FACES) {
            Vec3 var10 = var4.add(var9.getStepX() * 0.47, var9.getStepY() * 0.47, var9.getStepZ() * 0.47);
            BlockHitResult var11 = rayHits(var0, var1, var2, var10, var3);
            if (var11 != null) {
               return var11;
            }
         }

         return null;
      }
   }

   static BlockHitResult aimedHit(ClientLevel var0, LocalPlayer var1, BlockPos var2) {
      Vec3 var3 = var1.getEyePosition();
      Vec3 var4 = var3.add(var1.getViewVector(1.0F).scale(var1.blockInteractionRange()));
      return rayHits(var0, var1, var3, var4, var2);
   }

   static boolean withinReach(LocalPlayer var0, Vec3 var1, BlockHitResult var2, double var3) {
      double var5 = Math.max(0.0, var0.blockInteractionRange() - var3);
      return var1.distanceToSqr(var2.getLocation()) <= var5 * var5;
   }

   private static BlockHitResult rayHits(ClientLevel var0, LocalPlayer var1, Vec3 var2, Vec3 var3, BlockPos var4) {
      BlockHitResult var5 = var0.clip(new ClipContext(var2, var3, Block.COLLIDER, Fluid.NONE, var1));
      return var5.getType() == Type.BLOCK && var5.getBlockPos().equals(var4) ? var5 : null;
   }

   private static boolean hasExposedFace(ClientLevel var0, BlockPos var1) {
      for (Direction var5 : FACES) {
         BlockPos var6 = var1.relative(var5);
         if (var0.hasChunk(var6.getX() >> 4, var6.getZ() >> 4) && !var0.getBlockState(var6).isCollisionShapeFullBlock(var0, var6)) {
            return true;
         }
      }

      return false;
   }

   record Target(BlockPos block, List<Vec3> path) {
   }
}
