package io.github.worldautofish.mixin;

import io.github.worldautofish.BossBars;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.gui.components.BossHealthOverlay;
import net.minecraft.client.gui.components.LerpingBossEvent;
import net.minecraft.network.protocol.game.ClientboundBossEventPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps a copy of the boss bar texts at the top of the screen (such as "Chains: 6/6 | 21s"). */
@Mixin({BossHealthOverlay.class})
abstract class BossOverlayMixin {
   @Shadow
   @Final
   private Map<UUID, LerpingBossEvent> events;

   @Inject(method = {"update"}, at = {@At("TAIL")})
   private void worldAutofish$afterUpdate(ClientboundBossEventPacket packet, CallbackInfo info) {
      BossBars.update(this.events.values());
   }

   @Inject(method = {"reset"}, at = {@At("TAIL")})
   private void worldAutofish$afterReset(CallbackInfo info) {
      BossBars.update(java.util.List.of());
   }
}
