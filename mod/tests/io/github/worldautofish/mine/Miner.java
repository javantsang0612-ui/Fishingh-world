package io.github.worldautofish.mine;

import io.github.worldautofish.CoalMiner;
import io.github.worldautofish.MineActions;
import io.github.worldautofish.MineBody;
import io.github.worldautofish.MineEvents;
import io.github.worldautofish.MineWorld;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * A miner controller the simulator can drive: the mod's {@link CoalMiner} ({@link #CURRENT}) or the
 * 1.14.3 baseline {@link LegacyMiner} ({@link #BASELINE}). The simulator calls these the way
 * AutoFishClient calls the miner in the game: {@link #start} when F7 switches mining on, {@link #tick}
 * every client tick, {@link #teleportedUp} after an upward server teleport of two blocks or more.
 */
public interface Miner {
   String name();

   void setEvents(MineEvents events);

   void start();

   void tick(MineWorld world, MineBody body, MineActions actions);

   void teleportedUp(MineActions actions);

   void stopBreak(MineActions actions);

   boolean breaking();

   /** For checks: the current target, route and number of skipped blocks. */
   BlockPos targetBlock();

   List<Vec3> path();

   int skippedCount();

   /** A block changed in the world (a break, a server change, a refill). Hook for miners that cache. */
   default void blockChanged(BlockPos pos, BlockState state) {
   }

   Supplier<Miner> BASELINE = () -> new Miner() {
      private final LegacyMiner miner = new LegacyMiner();

      public String name() {
         return "baseline 1.14.3";
      }

      public void setEvents(MineEvents events) {
         this.miner.setEvents(events);
      }

      public void start() {
         this.miner.start();
      }

      public void tick(MineWorld world, MineBody body, MineActions actions) {
         this.miner.tick(world, body, actions);
      }

      public void teleportedUp(MineActions actions) {
         this.miner.teleportedUp(actions);
      }

      public void stopBreak(MineActions actions) {
         this.miner.stopBreak(actions);
      }

      public boolean breaking() {
         return this.miner.breaking();
      }

      public BlockPos targetBlock() {
         return this.miner.targetBlock();
      }

      public List<Vec3> path() {
         return this.miner.path();
      }

      public int skippedCount() {
         return this.miner.skippedCount();
      }
   };

   Supplier<Miner> CURRENT = () -> new Miner() {
      private final CoalMiner miner = new CoalMiner();

      public String name() {
         return "current (src CoalMiner)";
      }

      public void setEvents(MineEvents events) {
         this.miner.setEvents(events);
      }

      public void start() {
         this.miner.start();
      }

      public void tick(MineWorld world, MineBody body, MineActions actions) {
         this.miner.tick(world, body, actions);
      }

      public void teleportedUp(MineActions actions) {
         this.miner.teleportedUp(actions);
      }

      public void stopBreak(MineActions actions) {
         this.miner.stopBreak(actions);
      }

      public boolean breaking() {
         return this.miner.breaking();
      }

      public BlockPos targetBlock() {
         return this.miner.targetBlock();
      }

      public List<Vec3> path() {
         return this.miner.path();
      }

      public int skippedCount() {
         return this.miner.skippedCount();
      }

      public void blockChanged(BlockPos pos, BlockState state) {
         this.miner.blockChanged(pos);
      }
   };
}
