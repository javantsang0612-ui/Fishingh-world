package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import io.github.worldautofish.CrateBlocks;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Notes blocks the server places while playing, so a crate built out of blocks can be found, and
 * tells the F7 miner, which keeps what it knows of the blocks around it. Besides the server's
 * block updates, the miner hears of the two other ways blocks change on the client: a predicted
 * break the server corrects (syncBlockState, when the server's answer to the break arrives), and
 * chunk data received or dropped (onChunkLoaded / unload), whose blocks pass no block update.
 */
@Mixin({ClientLevel.class})
abstract class BlockChangeMixin {
   @Inject(method = {"setServerVerifiedBlockState"}, at = {@At("HEAD")})
   private void worldAutofish$beforeServerBlock(BlockPos pos, BlockState state, int flags, CallbackInfo info) {
      ClientLevel level = (ClientLevel)(Object)this;
      if (level.getBlockState(pos) != state) {
         CrateBlocks.changed(level, pos, state);
         AutoFishClient.serverBlockChanged(pos);
      }
   }

   @Inject(method = {"syncBlockState"}, at = {@At("HEAD")})
   private void worldAutofish$beforeSyncBlock(BlockPos pos, BlockState state, Vec3 playerPos, CallbackInfo info) {
      ClientLevel level = (ClientLevel)(Object)this;
      if (level.getBlockState(pos) != state) {
         AutoFishClient.serverBlockChanged(pos);
      }
   }

   @Inject(method = {"onChunkLoaded"}, at = {@At("TAIL")})
   private void worldAutofish$afterChunkLoaded(ChunkPos pos, CallbackInfo info) {
      AutoFishClient.chunkChanged(pos.x(), pos.z());
   }

   @Inject(method = {"unload"}, at = {@At("HEAD")})
   private void worldAutofish$beforeChunkUnload(LevelChunk chunk, CallbackInfo info) {
      ChunkPos pos = chunk.getPos();
      AutoFishClient.chunkChanged(pos.x(), pos.z());
   }
}
