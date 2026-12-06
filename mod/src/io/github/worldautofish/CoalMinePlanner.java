package io.github.worldautofish;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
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
 * Block rules and line-of-sight checks for the F7 miner (see {@link CoalMiner}, which picks the
 * targets). Works on {@link MineWorld} and {@link MineBody}, so the same code runs in the game and
 * in the offline mine simulator.
 */
final class CoalMinePlanner {
   /** Inset of the face points looked at when the middle of a block is hidden (as 1.14.3). */
   private static final double FACE_INSET = 0.47;

   private CoalMinePlanner() {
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

   /** The first block a straight look from {@code eye} at {@code ore} hits, if it is stone or cobblestone (what to dig toward buried coal). */
   static BlockPos firstFillerToward(BlockGetter level, Vec3 eye, BlockPos ore, CollisionContext collision) {
      BlockHitResult hit = level.clip(new ClipContext(eye, Vec3.atCenterOf(ore), Block.COLLIDER, Fluid.NONE, collision));
      BlockPos pos = hit.getBlockPos();
      return hit.getType() == Type.BLOCK && isFiller(level.getBlockState(pos)) ? pos.immutable() : null;
   }

   /** Whether a player with feet at {@code feet} (half width {@code halfWidth}) stands on {@code block}. */
   static boolean supportsPlayer(Vec3 var0, double var1, BlockPos var3) {
      double var4 = var0.y - var3.getY() - 1.0;
      return var4 >= -0.28
         && var4 <= 1.25
         && var0.x + var1 > var3.getX()
         && var0.x - var1 < var3.getX() + 1
         && var0.z + var1 > var3.getZ()
         && var0.z - var1 < var3.getZ() + 1;
   }

   /**
    * Where a look from {@code eye} first meets {@code block}, when nothing is in front of it: the
    * middle of the block, else the middle of one of the faces turned toward the eye. Null when it
    * is hidden. (The 1.14.3 miner also tried the three faces turned away, which a straight look
    * can only reach through one of the others.)
    */
   static BlockHitResult visibleHit(MineWorld world, MineBody body, Vec3 eye, BlockPos block) {
      Vec3 center = Vec3.atCenterOf(block);
      BlockHitResult hit = rayHits(world, body, eye, center, block);
      if (hit != null) {
         return hit;
      }
      for (Direction face : FACES) {
         double toward = (eye.x - center.x) * face.getStepX() + (eye.y - center.y) * face.getStepY() + (eye.z - center.z) * face.getStepZ();
         if (toward <= 0.5) {
            continue;
         }
         Vec3 point = center.add(face.getStepX() * FACE_INSET, face.getStepY() * FACE_INSET, face.getStepZ() * FACE_INSET);
         hit = rayHits(world, body, eye, point, block);
         if (hit != null) {
            return hit;
         }
      }
      return null;
   }

   private static final Direction[] FACES = Direction.values();

   /** What the crosshair is on, within reach (null for nothing). */
   static BlockHitResult crosshair(MineWorld world, MineBody body) {
      Vec3 eye = body.eyePosition();
      Vec3 end = eye.add(body.viewVector().scale(body.reach()));
      BlockHitResult hit = world.blocks().clip(new ClipContext(eye, end, Block.COLLIDER, Fluid.NONE, body.collision()));
      return hit.getType() == Type.BLOCK ? hit : null;
   }

   static BlockHitResult aimedHit(MineWorld world, MineBody body, BlockPos block) {
      BlockHitResult hit = crosshair(world, body);
      return hit != null && hit.getBlockPos().equals(block) ? hit : null;
   }

   static boolean withinReach(MineBody var0, Vec3 var1, BlockHitResult var2, double var3) {
      double var5 = Math.max(0.0, var0.reach() - var3);
      return var1.distanceToSqr(var2.getLocation()) <= var5 * var5;
   }

   private static BlockHitResult rayHits(MineWorld world, MineBody body, Vec3 from, Vec3 to, BlockPos block) {
      BlockHitResult hit = world.blocks().clip(new ClipContext(from, to, Block.COLLIDER, Fluid.NONE, body.collision()));
      return hit.getType() == Type.BLOCK && hit.getBlockPos().equals(block) ? hit : null;
   }

   /** Ticks a walk along {@code path} takes, from its start, at walking speed, with a little for starting, stopping and jumps. */
   static double walkTicks(List<Vec3> path, Vec3 from) {
      double length = 0.0;
      double jumps = 0.0;
      Vec3 previous = from;
      for (Vec3 point : path) {
         length += point.subtract(previous).horizontalDistance();
         if (point.y - previous.y > 0.6) {
            jumps++;
         }
         previous = point;
      }
      return length / PathSteering.WALK + 5.0 + 5.0 * jumps;
   }
}
