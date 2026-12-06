package io.github.worldautofish.mixin;

import io.github.worldautofish.AutoFishClient;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({KeyboardInput.class})
abstract class KeyboardInputMixin extends ClientInput {
   @Inject(
      method = {"tick"},
      at = {@At("RETURN")}
   )
   private void worldAutofish$walk(CallbackInfo var1) {
      if (AutoFishClient.shouldWalk(this.keyPresses)) {
         Vec2 var2 = AutoFishClient.walkingInput();
         this.keyPresses = new Input(var2.y > 0.02F, var2.y < -0.02F, var2.x > 0.02F, var2.x < -0.02F, AutoFishClient.shouldJump(), false, AutoFishClient.shouldSprint());
         this.moveVector = var2;
      }

      if (AutoFishClient.shouldSwimUp()) {
         // Fishing from inside the water: swim up to cast at a crate from above the surface.
         Input keys = this.keyPresses;
         this.keyPresses = new Input(keys.forward(), keys.backward(), keys.left(), keys.right(), true, keys.shift(), keys.sprint());
      }

      if (AutoFishClient.shouldSneak()) {
         Input keys = this.keyPresses;
         this.keyPresses = new Input(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), true, false);
      }
   }
}
