package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin({AbstractContainerScreen.class})
abstract class ContainerScreenMixin {
   @Shadow
   protected Slot hoveredSlot;
   @Shadow
   protected int leftPos;
   @Shadow
   protected int topPos;

   @Inject(
      method = {"extractContents"},
      at = {@At("TAIL")}
   )
   private void worldAutofish$highlightMathGameAnswer(GuiGraphicsExtractor var1, int var2, int var3, float var4, CallbackInfo var5) {
      AbstractContainerScreen var6 = (AbstractContainerScreen<?>)(Object)this;
      Slot var7 = AutoFishClient.highlightedMathGameAnswer(var6.getMenu());
      if (var7 != null) {
         int var8 = this.leftPos + var7.x;
         int var9 = this.topPos + var7.y;
         var1.outline(var8 - 1, var9 - 1, 18, 18, -10092667);
      }
   }

   @Inject(
      method = {"keyPressed"},
      at = {@At("HEAD")},
      cancellable = true
   )
   private void worldAutofish$handleSetupKey(KeyEvent var1, CallbackInfoReturnable<Boolean> var2) {
      if (AutoFishClient.handleContainerKey(var1, (AbstractContainerScreen<?>)(Object)this, this.hoveredSlot)) {
         var2.setReturnValue(true);
      }
   }
}
