package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({ClientCommonPacketListenerImpl.class})
abstract class IslandTransferMixin {
   @Inject(
      method = {"handleTransfer"},
      at = {@At(
         value = "INVOKE",
         target = "Lnet/minecraft/network/Connection;disconnect(Lnet/minecraft/network/chat/Component;)V"
      )}
   )
   private void worldAutofish$beforeServerTransfer(ClientboundTransferPacket var1, CallbackInfo var2) {
      AutoFishClient.beforeServerTransfer();
   }
}
