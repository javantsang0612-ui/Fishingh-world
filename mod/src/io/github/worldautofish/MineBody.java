package io.github.worldautofish;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/** The player as the F7 coal miner sees it: where it stands, looks and reaches. */
public interface MineBody {
   /** Feet position. */
   Vec3 position();

   Vec3 eyePosition();

   float eyeHeight();

   /** Bounding-box width (the game's getBbWidth()). */
   float bbWidth();

   boolean onGround();

   /** Block interaction range in blocks. */
   double reach();

   float yaw();

   float pitch();

   /** Movement per tick (the game's getDeltaMovement()). */
   Vec3 velocity();

   /** Unit view vector for the current rotation (the game's getViewVector(1.0F)). */
   Vec3 viewVector();

   /** Collision context for raycasts (the game's CollisionContext.of(player)). */
   CollisionContext collision();

   /**
    * Break progress a tick of hitting {@code state} at {@code pos} makes standing on the ground
    * with the held tool (the game's BlockState.getDestroyProgress): 1 / ticks to break it. The
    * miner uses it to weigh blocks against walking.
    */
   float destroyProgress(BlockState state, BlockPos pos);
}
