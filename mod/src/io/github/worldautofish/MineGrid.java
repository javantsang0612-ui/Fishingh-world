package io.github.worldautofish;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * What the F7 miner knows of the blocks around it: a small grid of block classes (open, filler,
 * coal, other solid) around the player, so a target can be picked without scanning the world
 * again after every block.
 *
 * <p>The grid covers the box the 1.14.3 miner scanned (12 blocks sideways, 6 up and down) plus a
 * one-block border, and moves along with the player (re-read where it moved). It is kept up to
 * date three ways: the miner's own breaks, block-change notifications ({@link #markDirty}, from
 * the server's block updates and the corrections of predicted breaks in the game, {@link
 * #markChunk} for chunk data and unloads; from the simulator's world in the tests), and a few
 * cells re-read every tick ({@link #verify}), so a change nothing reported is noticed within
 * seconds. Every change is passed to a {@link Listener},
 * so routes and visibility that depended on the block can be dropped.
 *
 * <p>It also keeps the coal in the grid and the stone/cobblestone with an open side, so candidates
 * are listed without a scan.
 */
final class MineGrid {
   static final byte UNKNOWN = 0;
   /** Nothing to collide with (air, plants; fluids too, but those carry {@link #HAZARD}): a side next to it is exposed, and the body fits. */
   static final byte OPEN = 1;
   static final byte FILLER = 2;
   static final byte COAL = 3;
   /** A full block the miner never breaks (bedrock, ores other than coal...). */
   static final byte SOLID = 4;
   static final byte UNLOADED = 5;
   /** Neither full nor empty (slabs, stairs, fences...): a side next to it counts as exposed (as 1.14.3), but nobody walks through it. */
   static final byte PARTIAL = 6;
   /**
    * Added to the codes above (never to coal or filler): the block holds a fluid (water, lava, a
    * waterlogged block) or hurts or traps a player in or on it (fire, magma, cobweb...; see
    * WalkPath.unsafe, the check the walking routes use). Such a cell is never walked through, stood
    * in or stood on, nor counted as a way out; for sight and exposure it counts as its shape does.
    */
   static final byte HAZARD = 0x10;

   static final int SCAN_RADIUS = 12;
   static final int SCAN_HEIGHT = 6;
   private static final int RX = SCAN_RADIUS + 1;
   private static final int RY = SCAN_HEIGHT + 1;
   private static final int SX = 2 * RX + 1;
   private static final int SY = 2 * RY + 1;
   static final int SIZE = SX * SY * SX;
   /** The grid moves once the player is this far from its centre. */
   private static final int MOVE_XZ = 3;
   private static final int MOVE_Y = 2;
   /** More notifications than this between two ticks: read everything again instead. */
   private static final int MAX_DIRTY = 4096;

   private byte[] cells = new byte[SIZE];
   private byte[] spare = new byte[SIZE];
   private boolean anchored;
   private int cx;
   private int cy;
   private int cz;
   private final LongOpenHashSet coal = new LongOpenHashSet();
   private final LongOpenHashSet exposedFiller = new LongOpenHashSet();
   /** Coal the grid moved away from (up to {@link #MAX_REMEMBERED}): somewhere to go when none is left nearby. */
   private final LongOpenHashSet remembered = new LongOpenHashSet();
   private static final int MAX_REMEMBERED = 256;
   private final LongArrayList dirty = new LongArrayList();
   /** Chunk columns loaded, sent again or unloaded since the last flush (chunk x in the high half, z in the low), where they overlap the grid. */
   private final LongArrayList dirtyChunks = new LongArrayList();
   private boolean overflow;
   private int verifyCursor;
   private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
   /** The first filler block {@link #dig} met (as BlockPos.asLong). */
   long firstBlocker;

   interface Listener {
      void changed(int x, int y, int z, byte before, byte after);
   }

   /** Forget everything (a mine reset, mining switched off). */
   void clear() {
      this.anchored = false;
      this.coal.clear();
      this.remembered.clear();
      this.exposedFiller.clear();
      this.dirty.clear();
      this.dirtyChunks.clear();
      this.overflow = false;
   }

   boolean anchored() {
      return this.anchored;
   }

   /** A block changed (or may have): it is read again at the next {@link #flush}. */
   void markDirty(BlockPos pos) {
      if (!this.anchored) {
         return;
      }
      if (this.dirty.size() >= MAX_DIRTY) {
         this.overflow = true;
      } else {
         this.dirty.add(pos.asLong());
      }
   }

   /**
    * A whole chunk column changed (chunk data received, or the chunk unloaded): where it overlaps
    * the grid it is read again at the next {@link #flush}. Block updates inside a chunk packet do
    * not pass through the game's block-change hook, so this is how they reach the grid.
    */
   void markChunk(int chunkX, int chunkZ) {
      if (!this.anchored || (chunkX << 4) + 15 < this.cx - RX || chunkX << 4 > this.cx + RX
         || (chunkZ << 4) + 15 < this.cz - RX || chunkZ << 4 > this.cz + RX) {
         return;
      }
      long key = (long)chunkX << 32 | chunkZ & 0xFFFFFFFFL;
      if (!this.dirtyChunks.contains(key)) {
         this.dirtyChunks.add(key);
      }
   }

   /** Reads the blocks (and chunk columns) reported changed since the last call. */
   void flush(MineWorld world, Listener listener) {
      if (this.overflow) {
         this.clear();
         return;
      }
      if (!this.anchored) {
         this.dirty.clear();
         this.dirtyChunks.clear();
         return;
      }
      BlockGetter level = world.blocks();
      for (int c = 0; c < this.dirtyChunks.size(); c++) {
         long key = this.dirtyChunks.getLong(c);
         int x0 = Math.max((int)(key >> 32) << 4, this.cx - RX);
         int x1 = Math.min(((int)(key >> 32) << 4) + 15, this.cx + RX);
         int z0 = Math.max((int)key << 4, this.cz - RX);
         int z1 = Math.min(((int)key << 4) + 15, this.cz + RX);
         for (int y = this.cy - RY; y <= this.cy + RY; y++) {
            for (int z = z0; z <= z1; z++) {
               for (int x = x0; x <= x1; x++) {
                  this.set(x, y, z, this.read(world, level, x, y, z), listener);
               }
            }
         }
      }
      this.dirtyChunks.clear();
      if (this.dirty.isEmpty()) {
         return;
      }
      for (int i = 0; i < this.dirty.size(); i++) {
         long p = this.dirty.getLong(i);
         int x = BlockPos.getX(p);
         int y = BlockPos.getY(p);
         int z = BlockPos.getZ(p);
         if (this.inGrid(x, y, z)) {
            this.set(x, y, z, this.read(world, level, x, y, z), listener);
         }
      }
      this.dirty.clear();
   }

   /** Keeps the grid around the player: fills it the first time, moves it when the player has walked away from its centre. */
   void follow(MineWorld world, Vec3 feet) {
      int px = Mth.floor(feet.x);
      int py = Mth.floor(feet.y);
      int pz = Mth.floor(feet.z);
      if (this.anchored && Math.abs(px - this.cx) <= MOVE_XZ && Math.abs(pz - this.cz) <= MOVE_XZ && Math.abs(py - this.cy) <= MOVE_Y) {
         return;
      }
      byte[] next = this.spare;
      java.util.Arrays.fill(next, UNKNOWN);
      if (this.anchored) {
         // Coal the grid leaves behind is remembered (where it was), the rest forgotten.
         for (LongIterator it = this.coal.iterator(); it.hasNext() && this.remembered.size() < MAX_REMEMBERED; ) {
            long key = it.nextLong();
            if (Math.abs(BlockPos.getX(key) - px) > RX || Math.abs(BlockPos.getY(key) - py) > RY || Math.abs(BlockPos.getZ(key) - pz) > RX) {
               this.remembered.add(key);
            }
         }
         // Keep what is known where the old and new grids overlap.
         for (int ly = 0; ly < SY; ly++) {
            int y = py - RY + ly;
            int oy = y - this.cy + RY;
            if (oy < 0 || oy >= SY) {
               continue;
            }
            for (int lz = 0; lz < SX; lz++) {
               int z = pz - RX + lz;
               int oz = z - this.cz + RX;
               if (oz < 0 || oz >= SX) {
                  continue;
               }
               for (int lx = 0; lx < SX; lx++) {
                  int x = px - RX + lx;
                  int ox = x - this.cx + RX;
                  if (ox >= 0 && ox < SX) {
                     next[(ly * SX + lz) * SX + lx] = this.cells[(oy * SX + oz) * SX + ox];
                  }
               }
            }
         }
      }
      this.spare = this.cells;
      this.cells = next;
      this.cx = px;
      this.cy = py;
      this.cz = pz;
      this.anchored = true;
      BlockGetter level = world.blocks();
      for (int i = 0; i < SIZE; i++) {
         byte code = this.cells[i];
         if (code == UNKNOWN || code == UNLOADED) {
            this.cells[i] = this.read(world, level, this.xOf(i), this.yOf(i), this.zOf(i));
         }
      }
      this.rebuild();
      if (!this.remembered.isEmpty()) {
         // Back in the grid: read again like the rest.
         this.remembered.removeIf(key -> this.inGrid(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key)));
      }
   }

   /** Coal seen earlier outside the grid now (it may be gone since: check before use). */
   LongOpenHashSet remembered() {
      return this.remembered;
   }

   /** Reads {@code count} known cells again, in turn, and reports any that changed. */
   void verify(MineWorld world, int count, Listener listener) {
      if (!this.anchored) {
         return;
      }
      BlockGetter level = world.blocks();
      for (int k = 0; k < count; k++) {
         int i = this.verifyCursor;
         this.verifyCursor = (this.verifyCursor + 1) % SIZE;
         int x = this.xOf(i);
         int y = this.yOf(i);
         int z = this.zOf(i);
         this.set(x, y, z, this.read(world, level, x, y, z), listener);
      }
   }

   /** Sets a cell the miner knows changed (its own break), reporting it. */
   void set(BlockPos pos, byte code, Listener listener) {
      if (this.inGrid(pos.getX(), pos.getY(), pos.getZ())) {
         this.set(pos.getX(), pos.getY(), pos.getZ(), code, listener);
      }
   }

   private void set(int x, int y, int z, byte code, Listener listener) {
      int i = this.index(x, y, z);
      byte before = this.cells[i];
      if (before == code) {
         return;
      }
      this.cells[i] = code;
      long key = BlockPos.asLong(x, y, z);
      if (code == COAL) {
         this.coal.add(key);
      } else if (before == COAL) {
         this.coal.remove(key);
      }
      this.updateExposure(x, y, z);
      if (exposing(before) != exposing(code)) {
         this.updateExposure(x + 1, y, z);
         this.updateExposure(x - 1, y, z);
         this.updateExposure(x, y + 1, z);
         this.updateExposure(x, y - 1, z);
         this.updateExposure(x, y, z + 1);
         this.updateExposure(x, y, z - 1);
      }
      if (listener != null) {
         listener.changed(x, y, z, before, code);
      }
   }

   private void updateExposure(int x, int y, int z) {
      if (!this.inner(x, y, z)) {
         return;
      }
      long key = BlockPos.asLong(x, y, z);
      if (this.cells[this.index(x, y, z)] == FILLER && this.exposed(x, y, z)) {
         this.exposedFiller.add(key);
      } else {
         this.exposedFiller.remove(key);
      }
   }

   private void rebuild() {
      this.coal.clear();
      this.exposedFiller.clear();
      for (int i = 0; i < SIZE; i++) {
         byte code = this.cells[i];
         if (code == COAL) {
            this.coal.add(BlockPos.asLong(this.xOf(i), this.yOf(i), this.zOf(i)));
         } else if (code == FILLER) {
            int x = this.xOf(i);
            int y = this.yOf(i);
            int z = this.zOf(i);
            if (this.inner(x, y, z) && this.exposed(x, y, z)) {
               this.exposedFiller.add(BlockPos.asLong(x, y, z));
            }
         }
      }
   }

   private byte read(MineWorld world, BlockGetter level, int x, int y, int z) {
      if (!world.hasChunk(x >> 4, z >> 4)) {
         return UNLOADED;
      }
      BlockPos pos = this.cursor.set(x, y, z);
      return classify(level, pos, level.getBlockState(pos));
   }

   static byte classify(BlockGetter level, BlockPos pos, BlockState state) {
      if (CoalMinePlanner.isCoal(state)) {
         return COAL;
      }
      if (CoalMinePlanner.isFiller(state)) {
         return FILLER;
      }
      byte shape = state.isCollisionShapeFullBlock(level, pos) ? SOLID : state.getCollisionShape(level, pos).isEmpty() ? OPEN : PARTIAL;
      return WalkPath.unsafe(state) ? (byte)(shape | HAZARD) : shape;
   }

   /** The code without the {@link #HAZARD} mark: what the block's shape is. */
   static byte shape(byte code) {
      return (byte)(code & ~HAZARD);
   }

   /** Holds a fluid or hurts a player (see {@link #HAZARD}). */
   static boolean hazard(byte code) {
      return (code & HAZARD) != 0;
   }

   // ---------------------------------------------------------------- Queries

   /** All coal in the grid (BlockPos.asLong values); filter with {@link #inScan}. */
   LongOpenHashSet coal() {
      return this.coal;
   }

   /** Stone and cobblestone in the scan box with an open side. */
   LongOpenHashSet exposedFiller() {
      return this.exposedFiller;
   }

   byte code(int x, int y, int z) {
      return this.inGrid(x, y, z) ? this.cells[this.index(x, y, z)] : UNKNOWN;
   }

   byte code(BlockPos pos) {
      return this.code(pos.getX(), pos.getY(), pos.getZ());
   }

   /** Within the box candidates are taken from (the grid without its border). */
   boolean inScan(int x, int y, int z) {
      return this.inner(x, y, z);
   }

   /** A side of the block borders a cell that is not a full block (as the 1.14.3 miner's hasExposedFace, from the grid). */
   boolean exposed(int x, int y, int z) {
      return exposing(this.code(x + 1, y, z)) || exposing(this.code(x - 1, y, z)) || exposing(this.code(x, y + 1, z))
         || exposing(this.code(x, y - 1, z)) || exposing(this.code(x, y, z + 1)) || exposing(this.code(x, y, z - 1));
   }

   static boolean exposing(byte code) {
      byte shape = shape(code);
      return shape == OPEN || shape == PARTIAL;
   }

   /** Coal blocks next to (x, y, z). */
   int coalAround(int x, int y, int z) {
      int n = 0;
      n += this.code(x + 1, y, z) == COAL ? 1 : 0;
      n += this.code(x - 1, y, z) == COAL ? 1 : 0;
      n += this.code(x, y + 1, z) == COAL ? 1 : 0;
      n += this.code(x, y - 1, z) == COAL ? 1 : 0;
      n += this.code(x, y, z + 1) == COAL ? 1 : 0;
      n += this.code(x, y, z - 1) == COAL ? 1 : 0;
      return n;
   }

   /**
    * The blocks between {@code from} and the centre of {@code goal}, walked cell by cell along the
    * straight line: the number of filler blocks to dig through before the goal is in sight, with
    * the first of them in {@link #firstBlocker}. -1 when the line meets anything else that is not
    * open (another coal block, which is a candidate of its own, or a block the miner never breaks)
    * or leaves the grid; 0 when nothing is in the way.
    */
   int dig(Vec3 from, BlockPos goal) {
      double tx = goal.getX() + 0.5;
      double ty = goal.getY() + 0.5;
      double tz = goal.getZ() + 0.5;
      double dx = tx - from.x;
      double dy = ty - from.y;
      double dz = tz - from.z;
      int x = Mth.floor(from.x);
      int y = Mth.floor(from.y);
      int z = Mth.floor(from.z);
      int stepX = dx > 0 ? 1 : dx < 0 ? -1 : 0;
      int stepY = dy > 0 ? 1 : dy < 0 ? -1 : 0;
      int stepZ = dz > 0 ? 1 : dz < 0 ? -1 : 0;
      double deltaX = stepX == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
      double deltaY = stepY == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
      double deltaZ = stepZ == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);
      double maxX = stepX == 0 ? Double.MAX_VALUE : deltaX * (stepX > 0 ? Mth.floor(from.x) + 1 - from.x : from.x - Mth.floor(from.x));
      double maxY = stepY == 0 ? Double.MAX_VALUE : deltaY * (stepY > 0 ? Mth.floor(from.y) + 1 - from.y : from.y - Mth.floor(from.y));
      double maxZ = stepZ == 0 ? Double.MAX_VALUE : deltaZ * (stepZ > 0 ? Mth.floor(from.z) + 1 - from.z : from.z - Mth.floor(from.z));
      int count = 0;
      this.firstBlocker = 0L;
      for (int steps = 0; steps < 96; steps++) {
         if (maxX < maxY && maxX < maxZ) {
            x += stepX;
            maxX += deltaX;
         } else if (maxY < maxZ) {
            y += stepY;
            maxY += deltaY;
         } else {
            z += stepZ;
            maxZ += deltaZ;
         }
         if (x == goal.getX() && y == goal.getY() && z == goal.getZ()) {
            return count;
         }
         byte code = this.code(x, y, z);
         if (code == FILLER) {
            if (count++ == 0) {
               this.firstBlocker = BlockPos.asLong(x, y, z);
            }
         } else if (shape(code) != OPEN) {
            // (The game's raycasts pass through fluids, fire and cobwebs, as this line does.)
            return -1;
         }
      }
      return -1;
   }

   // ---------------------------------------------------------------- Layout

   private boolean inGrid(int x, int y, int z) {
      return this.anchored && Math.abs(x - this.cx) <= RX && Math.abs(y - this.cy) <= RY && Math.abs(z - this.cz) <= RX;
   }

   private boolean inner(int x, int y, int z) {
      return this.anchored && Math.abs(x - this.cx) < RX && Math.abs(y - this.cy) < RY && Math.abs(z - this.cz) < RX;
   }

   private int index(int x, int y, int z) {
      return ((y - this.cy + RY) * SX + (z - this.cz + RX)) * SX + (x - this.cx + RX);
   }

   /** The cell's index in the grid, or -1 outside it. */
   int indexOf(int x, int y, int z) {
      return this.inGrid(x, y, z) ? this.index(x, y, z) : -1;
   }

   int xOf(int i) {
      return i % SX + this.cx - RX;
   }

   int zOf(int i) {
      return i / SX % SX + this.cz - RX;
   }

   int yOf(int i) {
      return i / (SX * SX) + this.cy - RY;
   }
}
