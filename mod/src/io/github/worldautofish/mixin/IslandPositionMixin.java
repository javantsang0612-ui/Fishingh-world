package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({ClientPacketListener.class})
abstract class IslandPositionMixin {
   @Inject(
      method = {"handleMovePlayer"},
      at = {@At("TAIL")}
   )
   private void worldAutofish$afterServerPosition(ClientboundPlayerPositionPacket var1, CallbackInfo var2) {
      AutoFishClient.afterServerPosition((ClientPacketListener)(Object)this);
   }

   /** A proxy (Velocity, BungeeCord) moving the player to another server: an island change, like a transfer. */
   @Inject(
      method = {"handleConfigurationStart"},
      at = {@At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;clearClientLevel(Lnet/minecraft/client/gui/screens/Screen;)V")}
   )
   private void worldAutofish$beforeReconfiguration(ClientboundStartConfigurationPacket packet, CallbackInfo info) {
      AutoFishClient.beforeServerTransfer();
   }
}
