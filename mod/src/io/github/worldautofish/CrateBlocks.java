package io.github.worldautofish;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Blocks the server has placed recently (not ones loaded with the world), with when. */
public final class CrateBlocks {
   private static final long KEEP_NANOS = TimeUnit.SECONDS.toNanos(120L);
   /** Only blocks this close to the player (blocks) are noted: the crate is looked for much closer. */
   private static final int NEAR = 64;
   /** In order of the last change (access order: a block placed again moves to the end). */
   private static final Map<BlockPos, Long> PLACED = new LinkedHashMap<>(256, 0.75F, true);
   private static ClientLevel level;

   private CrateBlocks() {
   }

   public static synchronized void changed(ClientLevel inLevel, BlockPos pos, BlockState state) {
      if (inLevel != level) {
         level = inLevel;
         PLACED.clear();
      }
      if (state.isAir() || state.getBlock() == net.minecraft.world.level.block.Blocks.WATER) {
         PLACED.remove(pos);
         return;
      }
      long now = System.nanoTime();
      net.minecraft.client.player.LocalPlayer player = net.minecraft.client.Minecraft.getInstance().player;
      if (player == null || pos.distSqr(player.blockPosition()) > NEAR * NEAR) {
         return;
      }
      PLACED.put(pos.immutable(), now);
      // The oldest are at the front: drop those too old to matter, and stop at the first that is not.
      for (Iterator<Long> it = PLACED.values().iterator(); it.hasNext() && now - it.next() > KEEP_NANOS;) {
         it.remove();
      }
   }

   /** Forgets everything (on leaving the world). */
   public static synchronized void reset() {
      level = null;
      PLACED.clear();
   }

   /** Blocks placed in this level within the last {@code seconds} seconds that are still there. */
   static synchronized List<BlockPos> recent(ClientLevel inLevel, long seconds) {
      List<BlockPos> out = new ArrayList<>();
      if (inLevel != level) {
         return out;
      }
      long since = System.nanoTime() - TimeUnit.SECONDS.toNanos(seconds);
      for (Map.Entry<BlockPos, Long> entry : PLACED.entrySet()) {
         if (entry.getValue() >= since && !inLevel.getBlockState(entry.getKey()).isAir()) {
            out.add(entry.getKey());
         }
      }
      return out;
   }
}
