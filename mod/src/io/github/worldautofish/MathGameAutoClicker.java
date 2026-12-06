package io.github.worldautofish;

import java.nio.file.Path;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * Clicks the Fishing Math Game answer that the mod highlights.
 *
 * <p>It asks {@link AutoFishClient#highlightedMathGameAnswer} for the slot, the same call that
 * draws the green outline, so it clicks only the outlined answer and nothing when the answer
 * is unclear. It waits until that answer has stayed the same for a short, slightly varied
 * moment, then clicks once. It clicks again only when the menu shows a new question.
 *
 * <p>If a menu looks like the math game but stays unsolved, it saves what it sees to
 * config/world-autofish-mathgame-debug.txt once, so the reader can be fixed.
 */
public final class MathGameAutoClicker implements ClientModInitializer, ClientTickEvents.EndTick {
   /** Ticks before clicking a highlighted answer (20 ticks = 1 s); a few random ticks are added. */
   private static final int CLICK_DELAY_TICKS = 10;
   /** Ticks a math-game-like menu may stay unsolved before the debug report is written. */
   private static final int REPORT_AFTER_TICKS = 40;

   private AbstractContainerMenu menu;
   private String pending;
   private String clicked;
   private int stableTicks;
   private int clickAfter;
   private int unsolvedTicks;
   private boolean reported;

   @Override
   public void onInitializeClient() {
      ClientTickEvents.END_CLIENT_TICK.register(this);
   }

   @Override
   public void onEndTick(Minecraft client) {
      LocalPlayer player = client.player;
      if (player == null || client.gameMode == null || client.gui == null) {
         this.reset();
         return;
      }
      Screen screen = client.gui.screen();
      if (!(screen instanceof AbstractContainerScreen<?> containerScreen)) {
         this.reset();
         return;
      }
      AbstractContainerMenu current = containerScreen.getMenu();
      if (current == null || current != player.containerMenu) {
         this.reset();
         return;
      }
      if (current != this.menu) {
         this.reset();
         this.menu = current;
      }

      Slot answer = AutoFishClient.highlightedMathGameAnswer(current);
      if (answer == null) {
         this.pending = null;
         this.stableTicks = 0;
         this.reportIfStuck(client, player, containerScreen, current);
         return;
      }
      this.unsolvedTicks = 0;

      String key = signature(current, player.getInventory(), answer);
      if (key.equals(this.clicked)) {
         return;
      }
      if (!key.equals(this.pending)) {
         this.pending = key;
         this.stableTicks = 0;
         this.clickAfter = CLICK_DELAY_TICKS + Human.RANDOM.nextInt(6);
         return;
      }
      if (++this.stableTicks < this.clickAfter) {
         return;
      }

      client.gameMode.handleContainerInput(current.containerId, answer.index, 0, ContainerInput.PICKUP, player);
      this.clicked = key;
      this.pending = null;
      this.stableTicks = 0;
   }

   private void reportIfStuck(Minecraft client, LocalPlayer player, AbstractContainerScreen<?> screen, AbstractContainerMenu current) {
      if (this.reported || !FishingMathGame.looksLikeMathGame(current, player.getInventory())) {
         return;
      }
      if (++this.unsolvedTicks < REPORT_AFTER_TICKS) {
         return;
      }
      this.reported = true;
      Path file = FishingMathGame.writeDebugReport(
         FabricLoader.getInstance().getConfigDir(), screen.getTitle().getString(), current, player.getInventory()
      );
      if (file != null) {
         player.sendSystemMessage(Component.literal(
            "[World Autofish] Could not solve this math game. Details saved to config/" + file.getFileName() + " - please send that file."
         ));
      }
   }

   private void reset() {
      this.menu = null;
      this.pending = null;
      this.clicked = null;
      this.stableTicks = 0;
      this.unsolvedTicks = 0;
      this.reported = false;
   }

   /** Identifies one question: the answer slot plus the names of every item in the menu. */
   private static String signature(AbstractContainerMenu menu, Inventory inventory, Slot answer) {
      StringBuilder key = new StringBuilder().append(answer.index);
      for (Slot slot : menu.slots) {
         if (slot.container == inventory) {
            continue;
         }
         ItemStack stack = slot.getItem();
         if (stack.isEmpty()) {
            continue;
         }
         key.append('|').append(slot.index).append('=').append(stack.getHoverName().getString());
      }
      return key.toString();
   }
}
