package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import io.github.worldautofish.BossBars;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sees titles, subtitles and action bar texts, in case the crate's chain counter is shown there.
 *
 * <p>At TAIL: these handlers first hand the packet over to the client thread (and return early on
 * the network thread by throwing), so TAIL runs once per packet, on the client thread.
 */
@Mixin({ClientPacketListener.class})
abstract class ScreenTextMixin {
   @Inject(method = {"setTitleText"}, at = {@At("TAIL")})
   private void worldAutofish$title(ClientboundSetTitleTextPacket packet, CallbackInfo info) {
      BossBars.title(packet.text());
      AutoFishClient.onScreenText(packet.text());
   }

   @Inject(method = {"setSubtitleText"}, at = {@At("TAIL")})
   private void worldAutofish$subtitle(ClientboundSetSubtitleTextPacket packet, CallbackInfo info) {
      BossBars.subtitle(packet.text());
      AutoFishClient.onScreenText(packet.text());
   }

   @Inject(method = {"setActionBarText"}, at = {@At("TAIL")})
   private void worldAutofish$actionBar(ClientboundSetActionBarTextPacket packet, CallbackInfo info) {
      BossBars.actionBar(packet.text());
   }
}
