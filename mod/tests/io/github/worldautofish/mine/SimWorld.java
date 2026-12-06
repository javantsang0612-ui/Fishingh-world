package io.github.worldautofish.mine;

import io.github.worldautofish.WalkPath;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * A finite voxel world of real block states for the mine simulator: a {@link BlockGetter} (so
 * vanilla raycasts, {@code BlockGetter.clip}, work on it) and a {@link WalkPath.Ground} (standing
 * spots and body room, worked out the way the mod's in-game ground does from collision shapes).
 *
 * <p>Everything outside the box is air. All chunks count as loaded.
 */
public final class SimWorld implements BlockGetter, WalkPath.Ground {
   static final BlockState AIR = Blocks.AIR.defaultBlockState();
   public final int sizeX;
   public final int sizeY;
   public final int sizeZ;
   private final BlockState[] blocks;
   private final Map<BlockState, AABB[]> boxes = new IdentityHashMap<>();
   /** Player body, for {@link #clear}: half width and height. */
   private final double halfWidth;
   private final double height;
   /** Called after every change (block breaks, server changes, refills). */
   private final List<BlockListener> listeners = new ArrayList<>();
   /**
    * Work counters (deterministic, unlike timings): block reads through the BlockGetter (the
    * planner's scans and the raycasts' own reads), raycasts, and the route searches' ground checks.
    */
   long blockReads;
   long raycasts;
   long surfaceCalls;
   long clearCalls;

   interface BlockListener {
      void changed(BlockPos pos, BlockState state);
   }

   public SimWorld(int sizeX, int sizeY, int sizeZ, double halfWidth, double height) {
      this.sizeX = sizeX;
      this.sizeY = sizeY;
      this.sizeZ = sizeZ;
      this.blocks = new BlockState[sizeX * sizeY * sizeZ];
      Arrays.fill(this.blocks, AIR);
      this.halfWidth = halfWidth;
      this.height = height;
   }

   void listen(BlockListener listener) {
      this.listeners.add(listener);
   }

   private int index(int x, int y, int z) {
      if (x < 0 || y < 0 || z < 0 || x >= this.sizeX || y >= this.sizeY || z >= this.sizeZ) {
         return -1;
      }
      return (y * this.sizeZ + z) * this.sizeX + x;
   }

   public BlockState get(int x, int y, int z) {
      int i = this.index(x, y, z);
      return i < 0 ? AIR : this.blocks[i];
   }

   /** Sets a block while building a layout (no listeners). */
   public void put(int x, int y, int z, BlockState state) {
      int i = this.index(x, y, z);
      if (i >= 0) {
         this.blocks[i] = state;
      }
   }

   /** Changes a block during a run: listeners hear about it. */
   public void set(BlockPos pos, BlockState state) {
      int i = this.index(pos.getX(), pos.getY(), pos.getZ());
      if (i >= 0 && this.blocks[i] != state) {
         this.blocks[i] = state;
         for (BlockListener listener : this.listeners) {
            listener.changed(pos.immutable(), state);
         }
      }
   }

   public BlockState[] snapshot() {
      return this.blocks.clone();
   }

   /** Puts back a snapshot (a mine reset); listeners hear about every block that changed. */
   public void restore(BlockState[] snapshot) {
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      for (int y = 0; y < this.sizeY; y++) {
         for (int z = 0; z < this.sizeZ; z++) {
            for (int x = 0; x < this.sizeX; x++) {
               int i = this.index(x, y, z);
               if (this.blocks[i] != snapshot[i]) {
                  this.set(pos.set(x, y, z), snapshot[i]);
               }
            }
         }
      }
   }

   public int count(java.util.function.Predicate<BlockState> what) {
      int n = 0;
      for (BlockState state : this.blocks) {
         if (what.test(state)) {
            n++;
         }
      }
      return n;
   }

   // ---------------------------------------------------------------- BlockGetter

   @Override
   public BlockState getBlockState(BlockPos pos) {
      this.blockReads++;
      return this.get(pos.getX(), pos.getY(), pos.getZ());
   }

   /** BlockGetter's own raycast, counted. */
   @Override
   public BlockHitResult clip(ClipContext context) {
      this.raycasts++;
      return BlockGetter.super.clip(context);
   }

   @Override
   public FluidState getFluidState(BlockPos pos) {
      return this.getBlockState(pos).getFluidState();
   }

   @Override
   public BlockEntity getBlockEntity(BlockPos pos) {
      return null;
   }

   @Override
   public int getHeight() {
      return this.sizeY;
   }

   @Override
   public int getMinY() {
      return 0;
   }

   // ---------------------------------------------------------------- Collision

   /** The collision boxes of a block state at the origin (cached per state). */
   AABB[] boxes(BlockState state) {
      AABB[] known = this.boxes.get(state);
      if (known == null) {
         VoxelShape shape = state.getCollisionShape(this, BlockPos.ZERO, CollisionContext.empty());
         known = shape.isEmpty() ? new AABB[0] : shape.toAabbs().toArray(new AABB[0]);
         this.boxes.put(state, known);
      }
      return known;
   }

   /** Whether any block collision box overlaps {@code box}. */
   boolean collides(AABB box) {
      int x0 = (int)Math.floor(box.minX);
      int x1 = (int)Math.floor(box.maxX - 1.0E-7);
      int y0 = (int)Math.floor(box.minY);
      int y1 = (int)Math.floor(box.maxY - 1.0E-7);
      int z0 = (int)Math.floor(box.minZ);
      int z1 = (int)Math.floor(box.maxZ - 1.0E-7);
      for (int x = x0; x <= x1; x++) {
         for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
               for (AABB b : this.boxes(this.get(x, y, z))) {
                  if (b.move(x, y, z).intersects(box)) {
                     return true;
                  }
               }
            }
         }
      }
      return false;
   }

   /** Block collision shapes near {@code box} (for movement, the way Entity.collide gathers them). */
   List<VoxelShape> shapesAround(AABB box) {
      List<VoxelShape> shapes = new ArrayList<>();
      int x0 = (int)Math.floor(box.minX - 1.0E-7) - 1;
      int x1 = (int)Math.floor(box.maxX + 1.0E-7) + 1;
      int y0 = (int)Math.floor(box.minY - 1.0E-7) - 1;
      int y1 = (int)Math.floor(box.maxY + 1.0E-7) + 1;
      int z0 = (int)Math.floor(box.minZ - 1.0E-7) - 1;
      int z1 = (int)Math.floor(box.maxZ + 1.0E-7) + 1;
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      for (int x = x0; x <= x1; x++) {
         for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
               BlockState state = this.get(x, y, z);
               if (this.boxes(state).length > 0) {
                  shapes.add(state.getCollisionShape(this, pos.set(x, y, z), CollisionContext.empty()).move(x, y, z));
               }
            }
         }
      }
      return shapes;
   }

   // ---------------------------------------------------------------- WalkPath.Ground (as the mod's WorldGround)

   @Override
   public double surface(int x, int y, int z) {
      this.surfaceCalls++;
      BlockState state = this.get(x, y, z);
      BlockState above = this.get(x, y + 1, z);
      // As WorldGround: no standing on a block that hurts (magma...), nor with the feet in a fluid, fire or cobweb.
      if (WalkPath.hazard(state) || WalkPath.unsafe(above)) {
         return Double.NaN;
      }
      AABB[] shape = this.boxes(state);
      if (shape.length == 0) {
         return Double.NaN;
      }
      double top = 0.0;
      for (AABB b : shape) {
         top = Math.max(top, b.maxY);
      }
      FluidState fluid = state.getFluidState();
      if (!fluid.isEmpty() && fluid.getHeight(this, new BlockPos(x, y, z)) > top - 1.0E-3) {
         return Double.NaN;
      }
      return y + top;
   }

   @Override
   public boolean clear(double x, double y, double z) {
      this.clearCalls++;
      return !this.collides(new AABB(x - this.halfWidth, y + 0.001, z - this.halfWidth, x + this.halfWidth, y + this.height, z + this.halfWidth));
   }

   /** A world with nothing in it, for block properties that need a BlockGetter. */
   static BlockGetter emptyGetter() {
      return new SimWorld(1, 1, 1, 0.3, 1.8);
   }
}
