package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({Minecraft.class})
abstract class FocusPauseMixin {
   @Inject(
      method = {"pauseIfInactive"},
      at = {@At("HEAD")},
      cancellable = true
   )
   private void worldAutofish$keepRunningWhenUnfocused(CallbackInfo var1) {
      Minecraft var2 = (Minecraft)(Object)this;
      if (var2.options.pauseOnLostFocus && !var2.getWindow().isFocused() && AutoFishClient.staysAwake(var2)) {
         var1.cancel();
      }
   }
}
