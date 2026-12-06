package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({Minecraft.class})
abstract class CoalAttackMixin {
   @Inject(
      method = {"continueAttack"},
      at = {@At(
         value = "INVOKE",
         target = "Lnet/minecraft/client/multiplayer/MultiPlayerGameMode;stopDestroyBlock()V"
      )},
      cancellable = true
   )
   private void worldAutofish$keepCoalBreakProgress(boolean var1, CallbackInfo var2) {
      if (AutoFishClient.holdingCoalBreak()) {
         var2.cancel();
      }
   }
}
