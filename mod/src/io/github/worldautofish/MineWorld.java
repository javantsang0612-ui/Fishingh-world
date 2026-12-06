package io.github.worldautofish;

import net.minecraft.world.level.BlockGetter;

/**
 * The world as the F7 coal miner sees it. In the game this is the client level; the offline mine
 * simulator in the tests provides its own, so the miner can be run and measured without the game.
 */
public interface MineWorld {
   /** Block states (and raycasts through {@link BlockGetter#clip}). */
   BlockGetter blocks();

   /** Whether the chunk column is loaded on the client. */
   boolean hasChunk(int chunkX, int chunkZ);

   /** The level's game time in ticks (skipped blocks are retried after a number of these). */
   long gameTime();

   /** Standing spots and body room for walking routes. */
   WalkPath.Ground ground();
}
