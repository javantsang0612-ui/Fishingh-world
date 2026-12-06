package io.github.worldautofish;

import net.minecraft.core.BlockPos;

/**
 * What the F7 coal miner decided, for measurement (the offline mine benchmark). The game passes
 * {@link #NONE}; nothing here changes what the miner does.
 */
public interface MineEvents {
   MineEvents NONE = new MineEvents() {
   };

   /** Why a target was picked: visible coal, the filler block hiding buried coal, or plain filler. */
   enum Kind {
      COAL,
      BLOCKER,
      FILLER
   }

   /** A new target; {@code pathPoints} is 0 when it can be mined from where the player stands. */
   default void targetChosen(BlockPos block, Kind kind, int pathPoints) {
   }

   /** A search found nothing to mine. */
   default void noTarget() {
   }

   /** The target was given up and is skipped for a while; {@code reason} says why. */
   default void targetSkipped(BlockPos block, String reason) {
   }

   /** The target is no longer there to mine (broken, or changed by the server). */
   default void targetGone(BlockPos block) {
   }

   /** Walking stalled, so the route is searched again. */
   default void replanned() {
   }

   /** The state was cleared by an upward teleport (a mine reset). */
   default void resetByTeleport() {
   }

   /** A dig route search (walking and digging, on the miner's grid) looked at {@code spots} spots. */
   default void digRouteSearched(int spots) {
   }
}
