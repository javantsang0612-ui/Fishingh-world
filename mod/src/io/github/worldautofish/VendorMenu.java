package io.github.worldautofish;

import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * Reads Captain Pinkfin's menus without any recorded setup.
 *
 * <p>The vendor's part of a menu is every slot that is not the player's own inventory. Buttons
 * are items there, recognised by their names ("Sell", "Confirm" and so on). Deposit slots are
 * the empty vendor slots that accept a fish.
 */
record VendorMenu(String title, AbstractContainerMenu container, Inventory inventory) {
   /** The button that opens the fish selling menu, or null. */
   Slot sellButton() {
      return this.bestButton(false);
   }

   /** The button that sells the fish put in the menu, or null. */
   Slot confirmButton() {
      return this.bestButton(true);
   }

   private Slot bestButton(boolean confirm) {
      Slot best = null;
      int bestScore = 0;
      for (Slot slot : this.container.slots) {
         // No fish check: a button's lore can list the fish and their total weight and value.
         if (!this.isVendorSlot(slot) || !slot.hasItem()) {
            continue;
         }
         int score = confirm ? confirmScore(label(slot)) : sellScore(label(slot));
         if (score > bestScore) {
            bestScore = score;
            best = slot;
         }
      }
      return best;
   }

   static int sellScore(String label) {
      if (label.contains("confirm") || isNavigation(label)) {
         return 0;
      }
      return switch (label) {
         case "sellfish", "sellyourfish", "sellfishmenu", "sellfishes", "sell" -> 3;
         default -> label.contains("sell") && label.contains("fish") ? 2 : label.contains("sell") ? 1 : 0;
      };
   }

   static int confirmScore(String label) {
      if (isNavigation(label)) {
         return 0;
      }
      if (label.contains("confirm")) {
         return 4;
      }
      return switch (label) {
         case "sell", "sellfish", "sellall", "sellallfish", "selldepositedfish", "sellitems" -> 3;
         default -> label.startsWith("sell") ? 2 : label.contains("sell") ? 1 : 0;
      };
   }

   /** A Sell or Confirm button, whatever its lore says. */
   private static boolean isButton(Slot slot) {
      String label = label(slot);
      return confirmScore(label) > 0 || sellScore(label) > 0;
   }

   private static boolean isNavigation(String label) {
      return label.contains("cancel") || label.contains("back") || label.contains("close") || label.contains("exit");
   }

   /** An empty vendor slot that takes this fish, skipping slots that refused one before. */
   Slot depositSlot(ItemStack fish, Set<Integer> refused) {
      for (Slot slot : this.container.slots) {
         if (this.isVendorSlot(slot) && !slot.hasItem() && !refused.contains(slot.index) && slot.mayPlace(fish)) {
            return slot;
         }
      }
      return null;
   }

   boolean hasDepositSpace(Set<Integer> refused) {
      for (Slot slot : this.container.slots) {
         if (this.isVendorSlot(slot) && !slot.hasItem() && !refused.contains(slot.index)) {
            return true;
         }
      }
      return false;
   }

   /** A fish worth selling in the player's inventory part of this menu (never junk), skipping the given slots. */
   Slot nextFish(Set<Integer> skip) {
      for (Slot slot : this.container.slots) {
         int index = slot.getContainerSlot();
         if (slot.container == this.inventory && index >= 0 && index < 36 && slot.isActive() && !skip.contains(slot.index)
            && CatchFilter.isFish(slot.getItem()) && CatchFilter.classify(slot.getItem()) != CatchFilter.Decision.DROP) {
            return slot;
         }
      }
      return null;
   }

   /** Fish sitting in the vendor's part of the menu. */
   int fishInMenu() {
      int count = 0;
      for (Slot slot : this.container.slots) {
         if (this.isVendorSlot(slot) && slot.hasItem() && !isButton(slot) && CatchFilter.isFish(slot.getItem())) {
            count += slot.getItem().getCount();
         }
      }
      return count;
   }

   /** Whether any vendor slot has an item yet (the server has sent the menu's contents). */
   boolean loaded() {
      for (Slot slot : this.container.slots) {
         if (this.isVendorSlot(slot) && slot.hasItem()) {
            return true;
         }
      }
      return false;
   }

   /** Changes whenever the vendor shows a different page. */
   String fingerprint() {
      StringBuilder out = new StringBuilder(this.title).append('#').append(this.container.slots.size());
      for (Slot slot : this.container.slots) {
         if (this.isVendorSlot(slot) && slot.hasItem() && (isButton(slot) || !CatchFilter.isFish(slot.getItem()))) {
            out.append('|').append(slot.index).append(':').append(BuiltInRegistries.ITEM.getKey(slot.getItem().getItem()))
               .append(':').append(slot.getItem().getHoverName().getString());
         }
      }
      return out.toString();
   }

   private boolean isVendorSlot(Slot slot) {
      return slot.container != this.inventory && slot.isActive();
   }

   /** A button's name as lower-case letters only. */
   static String label(Slot slot) {
      StringBuilder letters = new StringBuilder();
      FishingMathGame.clean(slot.getItem().getHoverName().getString()).codePoints().filter(Character::isLetter).forEach(letters::appendCodePoint);
      return letters.toString();
   }
}
