package io.github.worldautofish;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Edits the statistics panel: drag it to where it should sit, choose the layout, scale, background
 * opacity and which lines it shows. Changes show at once and are saved when the screen closes.
 */
final class HudEditScreen extends Screen {
   private final Screen parent;
   private final CloudBridge bridge;
   private int[] box = new int[4];
   private boolean dragging;
   private double grabX;
   private double grabY;

   HudEditScreen(Screen parent) {
      super(Component.translatable("world_autofish.hud_edit.title"));
      this.parent = parent;
      this.bridge = CloudBridge.get();
   }

   @Override
   protected void init() {
      if (this.bridge == null) {
         this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose()).bounds(this.width / 2 - 100, this.height / 2, 200, 20).build());
         return;
      }
      HudConfig config = this.bridge.hud;
      int columnWidth = 150;
      int left = this.width / 2 - columnWidth - 4;
      int right = this.width / 2 + 4;
      int y = this.height / 2 - 70;
      this.addRenderableWidget(Button.builder(visibleLabel(config), b -> {
         config.visible = !config.visible;
         b.setMessage(visibleLabel(config));
      }).bounds(left, y, columnWidth, 20).build());
      this.addRenderableWidget(Button.builder(layoutLabel(config), b -> {
         config.compact = !config.compact;
         b.setMessage(layoutLabel(config));
      }).bounds(right, y, columnWidth, 20).build());
      y += 24;
      this.addRenderableWidget(new Slider(left, y, columnWidth, (config.scale - HudConfig.MIN_SCALE) / (HudConfig.MAX_SCALE - HudConfig.MIN_SCALE), true));
      this.addRenderableWidget(new Slider(right, y, columnWidth, config.opacity, false));
      y += 28;
      int half = (columnWidth - 4) / 2;
      int index = 0;
      for (String line : HudConfig.LINES) {
         int column = index % 4;
         int x = column < 2 ? left + column * (half + 4) : right + (column - 2) * (half + 4);
         int rowY = y + index / 4 * 22;
         this.addRenderableWidget(Button.builder(lineLabel(config, line), b -> {
            config.show(line, !config.shows(line));
            b.setMessage(lineLabel(config, line));
         }).bounds(x, rowY, half, 20).build());
         index++;
      }
      y += (HudConfig.LINES.size() + 3) / 4 * 22 + 6;
      this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.hud_edit.reset"), b -> {
         config.reset();
         this.rebuildWidgets();
      }).bounds(left, y, half, 20).build());
      this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.hud_edit.cloud"), b -> {
         this.bridge.saveHud();
         this.minecraft.gui.setScreen(new CloudSettingsScreen(this));
      }).bounds(left + half + 4, y, half, 20).build());
      this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose()).bounds(right, y, columnWidth, 20).build());
   }

   private static Component visibleLabel(HudConfig config) {
      return Component.translatable(config.visible ? "world_autofish.hud_edit.shown" : "world_autofish.hud_edit.hidden");
   }

   private static Component layoutLabel(HudConfig config) {
      return Component.translatable(config.compact ? "world_autofish.hud_edit.compact" : "world_autofish.hud_edit.expanded");
   }

   private static Component lineLabel(HudConfig config, String line) {
      return Component.translatable("world_autofish.hud_line." + line)
         .append(": ")
         .append(config.shows(line) ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF);
   }

   @Override
   public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
      super.extractRenderState(graphics, mouseX, mouseY, partialTick);
      graphics.centeredText(this.font, this.title, this.width / 2, 8, 0xFFFFFFFF);
      graphics.centeredText(this.font, Component.translatable("world_autofish.hud_edit.drag"), this.width / 2, 20, 0xFFAAAAAA);
      if (this.bridge != null) {
         HudLines.Data data = this.bridge.hudData();
         this.box = CloudHud.draw(graphics, this.font, this.bridge.hud, data != null ? data : CloudHud.example(), true);
      }
   }

   @Override
   public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
      if (super.mouseClicked(event, doubleClick)) {
         return true;
      }
      if (this.bridge != null && event.button() == 0 && this.inBox(event.x(), event.y())) {
         this.dragging = true;
         this.grabX = event.x() - this.box[0];
         this.grabY = event.y() - this.box[1];
         return true;
      }
      return false;
   }

   @Override
   public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
      if (this.dragging && this.bridge != null) {
         int left = (int)Math.round(event.x() - this.grabX);
         int top = (int)Math.round(event.y() - this.grabY);
         this.bridge.hud.moveTo(left, top, this.width, this.height, this.box[2], this.box[3]);
         return true;
      }
      return super.mouseDragged(event, dx, dy);
   }

   @Override
   public boolean mouseReleased(MouseButtonEvent event) {
      if (this.dragging) {
         this.dragging = false;
         return true;
      }
      return super.mouseReleased(event);
   }

   private boolean inBox(double x, double y) {
      return x >= this.box[0] && y >= this.box[1] && x < this.box[0] + this.box[2] && y < this.box[1] + this.box[3];
   }

   @Override
   public void onClose() {
      if (this.bridge != null) {
         this.bridge.saveHud();
      }
      this.minecraft.gui.setScreen(this.parent);
   }

   @Override
   public boolean isPauseScreen() {
      return false;
   }

   /** The scale (0.5 to 2.0) or the background opacity (0 to 100 %). */
   private final class Slider extends AbstractSliderButton {
      private final boolean scale;

      Slider(int x, int y, int width, double value, boolean scale) {
         super(x, y, width, 20, Component.empty(), Math.max(0.0, Math.min(1.0, value)));
         this.scale = scale;
         this.updateMessage();
      }

      @Override
      protected void updateMessage() {
         if (this.scale) {
            double shown = HudConfig.MIN_SCALE + this.value * (HudConfig.MAX_SCALE - HudConfig.MIN_SCALE);
            this.setMessage(Component.translatable("world_autofish.hud_edit.scale", String.format(java.util.Locale.ROOT, "%.2f", shown)));
         } else {
            this.setMessage(Component.translatable("world_autofish.hud_edit.opacity", Math.round(this.value * 100.0) + "%"));
         }
      }

      @Override
      protected void applyValue() {
         HudConfig config = HudEditScreen.this.bridge.hud;
         if (this.scale) {
            double raw = HudConfig.MIN_SCALE + this.value * (HudConfig.MAX_SCALE - HudConfig.MIN_SCALE);
            config.setScale(Math.round(raw * 20.0) / 20.0);
         } else {
            config.setOpacity(this.value);
         }
      }
   }
}
