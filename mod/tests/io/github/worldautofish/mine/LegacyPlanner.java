package io.github.worldautofish.mine;

import io.github.worldautofish.MineBody;
import io.github.worldautofish.MineEvents;
import io.github.worldautofish.MineWorld;
import io.github.worldautofish.WalkPath;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.ClipContext.Block;
import net.minecraft.world.level.ClipContext.Fluid;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult.Type;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * BASELINE COPY, DO NOT CHANGE: the mod's CoalMinePlanner as it was in 1.14.3 / 1.16.0, ported
 * one for one from ClientLevel/LocalPlayer to {@link MineWorld}/{@link MineBody}. Kept so the old
 * miner can be measured against the new one.
 */
final class LegacyPlanner {
   private static final int SCAN_RADIUS = 12;
   private static final int SCAN_HEIGHT = 6;
   private static final int MAX_ROUTE_ATTEMPTS = 12;
   private static final Direction[] FACES = Direction.values();

   private LegacyPlanner() {
   }

   static boolean hasPickaxe(ItemStack var0) {
      BlockState var1 = Blocks.COAL_ORE.defaultBlockState();
      return var0.is(var0x -> var0x.is(ItemTags.PICKAXES)) || var0.getDestroySpeed(var1) > 1.0F && var0.isCorrectToolForDrops(var1);
   }

   static boolean isCoal(BlockState var0) {
      return var0.is(Blocks.COAL_ORE) || var0.is(Blocks.DEEPSLATE_COAL_ORE);
   }

   static boolean isFiller(BlockState state) {
      return state.is(Blocks.STONE) || state.is(Blocks.COBBLESTONE);
   }

   static boolean isMineable(BlockState state) {
      return isCoal(state) || isFiller(state);
   }

   static Target find(MineWorld world, MineBody player, Set<BlockPos> skipped) {
      BlockGetter level = world.blocks();
      List<BlockPos> coal = new ArrayList<>();
      List<BlockPos> exposedCoal = new ArrayList<>();
      List<BlockPos> filler = new ArrayList<>();
      BlockPos origin = BlockPos.containing(player.position());
      for (BlockPos pos : BlockPos.betweenClosed(
         origin.offset(-SCAN_RADIUS, -SCAN_HEIGHT, -SCAN_RADIUS), origin.offset(SCAN_RADIUS, SCAN_HEIGHT, SCAN_RADIUS))) {
         if (!world.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) || skipped.contains(pos)) {
            continue;
         }
         BlockState state = level.getBlockState(pos);
         if (isCoal(state)) {
            BlockPos ore = pos.immutable();
            coal.add(ore);
            if (hasExposedFace(world, pos)) {
               exposedCoal.add(ore);
            }
         } else if (isFiller(state) && hasExposedFace(world, pos)) {
            filler.add(pos.immutable());
         }
      }

      Vec3 eye = player.eyePosition();
      Comparator<BlockPos> nearest = Comparator.comparingDouble(pos -> eye.distanceToSqr(Vec3.atCenterOf(pos)));
      exposedCoal.sort(nearest);
      Target target = findReachable(world, player, eye, exposedCoal, MineEvents.Kind.COAL);
      if (target != null) {
         return target;
      }

      coal.sort(nearest);
      Set<BlockPos> blockers = new LinkedHashSet<>();
      CollisionContext collision = player.collision();
      for (BlockPos ore : coal) {
         BlockPos blocker = firstFillerToward(level, eye, ore, collision);
         if (blocker != null && !skipped.contains(blocker)) {
            blockers.add(blocker);
         }
      }
      target = findReachable(world, player, eye, blockers, MineEvents.Kind.BLOCKER);
      if (target != null) {
         return target;
      }

      filler.sort(nearest);
      return findReachable(world, player, eye, filler, MineEvents.Kind.FILLER);
   }

   static BlockPos firstFillerToward(BlockGetter level, Vec3 eye, BlockPos ore, CollisionContext collision) {
      BlockHitResult hit = level.clip(new ClipContext(eye, Vec3.atCenterOf(ore), Block.COLLIDER, Fluid.NONE, collision));
      BlockPos pos = hit.getBlockPos();
      return hit.getType() == Type.BLOCK && isFiller(level.getBlockState(pos)) ? pos.immutable() : null;
   }

   private static Target findReachable(MineWorld level, MineBody player, Vec3 eye, Iterable<BlockPos> candidates, MineEvents.Kind kind) {
      List<BlockPos> routeCandidates = new ArrayList<>();
      Vec3 feet = player.position();
      double halfWidth = player.bbWidth() / 2.0F;
      double reachToCenter = player.reach() + 1.0;
      for (BlockPos pos : candidates) {
         boolean tryRoute = player.onGround() && routeCandidates.size() < MAX_ROUTE_ATTEMPTS;
         if (!tryRoute && eye.distanceToSqr(Vec3.atCenterOf(pos)) > reachToCenter * reachToCenter) {
            continue;
         }
         BlockHitResult hit = visibleHit(level, player, eye, pos);
         if (hit != null && withinReach(player, eye, hit, 0.0) && !supportsPlayer(feet, halfWidth, pos)) {
            return new Target(pos, List.of(), kind);
         }
         if (tryRoute && hit != null) {
            routeCandidates.add(pos);
         }
      }

      for (BlockPos pos : routeCandidates) {
         List<Vec3> path = approach(level, player, pos);
         if (!path.isEmpty()) {
            return new Target(pos, path, kind);
         }
      }
      return null;
   }

   static List<Vec3> approach(MineWorld var0, MineBody var1, BlockPos var2) {
      WalkPath.Ground var3 = var0.ground();
      ArrayList<Vec3> var4 = new ArrayList<>();
      int var5 = Mth.ceil(Math.min(var1.reach(), 6.0));

      for (int var6 = -var5; var6 <= var5; var6++) {
         for (int var7 = -var5; var7 <= var5; var7++) {
            int var8 = var2.getX() + var7;
            int var9 = var2.getZ() + var6;

            for (int var10 = var2.getY() - 3; var10 <= var2.getY() + 1; var10++) {
               double var11 = var3.surface(var8, var10, var9);
               if (Double.isFinite(var11)) {
                  Vec3 var13 = new Vec3(var8 + 0.5, var11, var9 + 0.5);
                  if (var3.clear(var13.x, var13.y, var13.z) && !supportsPlayer(var13, var1.bbWidth() / 2.0F, var2)) {
                     Vec3 var14 = var13.add(0.0, var1.eyeHeight(), 0.0);
                     if (!(var14.distanceToSqr(Vec3.atCenterOf(var2)) > Math.pow(var1.reach() + 0.5, 2.0))) {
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
         List<Vec3> var18 = LegacyWalkPath.find(var3, var1.position(), var17);
         if (!var18.isEmpty() && var18.getLast().distanceToSqr(var17) <= 0.16) {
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

   static BlockHitResult visibleHit(MineWorld var0, MineBody var1, Vec3 var2, BlockPos var3) {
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

   static BlockHitResult aimedHit(MineWorld var0, MineBody var1, BlockPos var2) {
      Vec3 var3 = var1.eyePosition();
      Vec3 var4 = var3.add(var1.viewVector().scale(var1.reach()));
      return rayHits(var0, var1, var3, var4, var2);
   }

   static boolean withinReach(MineBody var0, Vec3 var1, BlockHitResult var2, double var3) {
      double var5 = Math.max(0.0, var0.reach() - var3);
      return var1.distanceToSqr(var2.getLocation()) <= var5 * var5;
   }

   private static BlockHitResult rayHits(MineWorld var0, MineBody var1, Vec3 var2, Vec3 var3, BlockPos var4) {
      BlockHitResult var5 = var0.blocks().clip(new ClipContext(var2, var3, Block.COLLIDER, Fluid.NONE, var1.collision()));
      return var5.getType() == Type.BLOCK && var5.getBlockPos().equals(var4) ? var5 : null;
   }

   private static boolean hasExposedFace(MineWorld world, BlockPos var1) {
      BlockGetter var0 = world.blocks();
      for (Direction var5 : FACES) {
         BlockPos var6 = var1.relative(var5);
         if (world.hasChunk(var6.getX() >> 4, var6.getZ() >> 4) && !var0.getBlockState(var6).isCollisionShapeFullBlock(var0, var6)) {
            return true;
         }
      }

      return false;
   }

   /** A block to mine, the walking route to a spot it can be mined from (empty when in reach), and why it was picked. */
   record Target(BlockPos block, List<Vec3> path, MineEvents.Kind kind) {
   }
}
