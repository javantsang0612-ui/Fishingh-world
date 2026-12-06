package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.SoundEngine.PlayResult;
import net.minecraft.sounds.SoundEvents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin({SoundManager.class})
abstract class BobberSoundMixin {
   @Inject(
      method = {"play"},
      at = {@At("HEAD")}
   )
   private void worldAutofish$onBobberSplash(SoundInstance var1, CallbackInfoReturnable<PlayResult> var2) {
      if (!var1.isRelative() && var1.getIdentifier().equals(SoundEvents.FISHING_BOBBER_SPLASH.location())) {
         AutoFishClient.onBobberSplash(var1.getX(), var1.getY(), var1.getZ());
      }
   }
}
