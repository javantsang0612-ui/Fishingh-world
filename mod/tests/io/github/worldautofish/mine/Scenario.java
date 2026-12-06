package io.github.worldautofish.mine;

import java.util.List;
import java.util.function.Function;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * A reproducible mine: a layout built from a fixed seed, where the player starts, what the server
 * does during the run, and how many ticks the run lasts.
 */
public record Scenario(String name, String description, long seed, int ticks, Function<Long, Layout> builder) {
   /**
    * The built world, where the player starts (feet) facing {@code yaw}, the server events, and
    * the blocks a mine reset puts back ({@code refill}; null for the world as built).
    */
   public record Layout(SimWorld world, Vec3 spawn, float yaw, List<MineSim.SimEvent> events, BlockState[] refill) {
      public Layout(SimWorld world, Vec3 spawn, float yaw, List<MineSim.SimEvent> events) {
         this(world, spawn, yaw, events, null);
      }
   }

   public Layout build() {
      return this.builder.apply(this.seed);
   }

   public Scenario withTicks(int ticks) {
      return new Scenario(this.name, this.description, this.seed, ticks, this.builder);
   }
}
