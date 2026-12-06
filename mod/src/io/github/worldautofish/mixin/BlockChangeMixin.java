package io.github.worldautofish.mixin;

import io.github.worldautofish.CrateBlocks;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Notes blocks the server places while playing, so a crate built out of blocks can be found. */
@Mixin({ClientLevel.class})
abstract class BlockChangeMixin {
   @Inject(method = {"setServerVerifiedBlockState"}, at = {@At("HEAD")})
   private void worldAutofish$beforeServerBlock(BlockPos pos, BlockState state, int flags, CallbackInfo info) {
      ClientLevel level = (ClientLevel)(Object)this;
      if (level.getBlockState(pos) != state) {
         CrateBlocks.changed(level, pos, state);
      }
   }
}
