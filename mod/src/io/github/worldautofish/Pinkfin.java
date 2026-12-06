package io.github.worldautofish;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.AABB;

/**
 * Finds Captain Pinkfin, the fish vendor, among the entities the client can see.
 *
 * <p>The name is compared by its letters only, so colours, symbols and spacing around
 * "Captain Pinkfin" do not matter. If the name belongs to a floating text (an armour stand or
 * text display), the NPC standing under it is used instead.
 */
final class Pinkfin {
   static final String NAME = "Captain Pinkfin";
   private static final String KEY = "captainpinkfin";

   private Pinkfin() {
   }

   /** The nearest Captain Pinkfin, or null when none is loaded. */
   static Entity find(ClientLevel level, LocalPlayer player) {
      Entity best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      for (Entity entity : level.entitiesForRendering()) {
         if (entity == player || !entity.isAlive() || !named(entity)) {
            continue;
         }
         Entity npc = isFloatingText(entity) ? npcUnder(level, player, entity) : entity;
         double distance = npc.distanceToSqr(player);
         if (distance < bestDistance) {
            bestDistance = distance;
            best = npc;
         }
      }
      return best;
   }

   static boolean named(Entity entity) {
      return matches(entity.getCustomName()) || matches(entity.getName()) || matches(entity.getDisplayName());
   }

   private static boolean matches(Component name) {
      if (name == null) {
         return false;
      }
      StringBuilder letters = new StringBuilder();
      FishingMathGame.clean(name.getString()).codePoints().filter(Character::isLetter).forEach(letters::appendCodePoint);
      return letters.toString().contains(KEY);
   }

   private static boolean isFloatingText(Entity entity) {
      return entity instanceof ArmorStand || entity instanceof Display;
   }

   /** The NPC a floating name hangs over, or the floating name itself if nothing stands there. */
   private static Entity npcUnder(ClientLevel level, LocalPlayer player, Entity label) {
      AABB area = new AABB(label.getX() - 1.5, label.getY() - 4.0, label.getZ() - 1.5, label.getX() + 1.5, label.getY() + 0.5, label.getZ() + 1.5);
      Entity best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      for (Entity entity : level.getEntities(label, area, e -> e != player && e instanceof LivingEntity && !(e instanceof ArmorStand) && e.isAlive())) {
         double dx = entity.getX() - label.getX();
         double dz = entity.getZ() - label.getZ();
         double distance = dx * dx + dz * dz;
         if (distance < bestDistance) {
            bestDistance = distance;
            best = entity;
         }
      }
      return best != null ? best : label;
   }
}
