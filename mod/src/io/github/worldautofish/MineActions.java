package io.github.worldautofish;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec2;

/** What the F7 coal miner does to the game in a tick. */
public interface MineActions {
   /**
    * Movement keys for the next player tick: {@code input} is the move vector (x strafe left, y
    * forward) and is only used when {@code walk} is set. Not calling this in a tick means no keys.
    */
   void steer(Vec2 input, boolean walk, boolean jump);

   /** Sets the player's rotation (the miner limits how fast it turns). */
   void look(float yaw, float pitch);

   /** The game mode's startDestroyBlock; true when the hand swings. */
   boolean startDestroy(BlockPos pos, Direction face);

   /** The game mode's continueDestroyBlock; true when the hand swings. */
   boolean continueDestroy(BlockPos pos, Direction face);

   /** The game mode's isDestroying(). */
   boolean destroying();

   /** The game mode's stopDestroyBlock(). */
   void stopDestroy();

   /** Crack particles on the block and a swing of the main hand. */
   void swing(BlockPos pos, Direction face);
}
