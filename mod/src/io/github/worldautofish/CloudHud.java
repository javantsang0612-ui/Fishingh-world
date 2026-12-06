package io.github.worldautofish;

import java.math.BigDecimal;
import java.util.List;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.resources.language.I18n;

/**
 * The in-game statistics panel: a small dark panel with the session's figures, drawn after the
 * chat. It only draws what {@link CloudBridge} worked out in its last second, so it costs next to
 * nothing per frame. It is left out of screenshots, hidden with F1, while the F3 screen is up and
 * while its edit screen (which draws its own preview) is open.
 */
final class CloudHud implements HudElement {
   static final int PAD = 4;
   static final int GAP = 8;
   private static final String TITLE = "World Autofish";
   private final CloudBridge bridge;

   CloudHud(CloudBridge bridge) {
      this.bridge = bridge;
   }

   @Override
   public void extractRenderState(GuiGraphicsExtractor graphics, DeltaTracker delta) {
      if (this.bridge.hideHudForCapture) {
         this.bridge.framesWithoutHud++;
         return;
      }
      Minecraft mc = Minecraft.getInstance();
      HudConfig config = this.bridge.hud;
      HudLines.Data data = this.bridge.hudData();
      if (!config.visible || data == null || mc.player == null || mc.gui.screen() instanceof HudEditScreen
         || mc.gui.hud.getDebugOverlay().showDebugScreen()) {
         return;
      }
      draw(graphics, mc.font, config, data, false);
   }

   /** Figures for the edit screen's preview when there are none yet. */
   static HudLines.Data example() {
      return new HudLines.Data("fishing", true, 9258L, new BigDecimal("15840000"), new BigDecimal("248500"), new BigDecimal("264340000"),
         new BigDecimal("6160000"), new BigDecimal("96630"), 1284L, 3842L, 23, 36, "connected");
   }

   /** The panel's size before scaling: {width, height}. */
   static int[] size(Font font, HudConfig config, List<HudLines.Row> rows) {
      int labels = 0;
      int values = 0;
      int widest = config.compact ? 0 : font.width(TITLE);
      for (HudLines.Row row : rows) {
         int label = row.labelKey() == null ? 0 : font.width(I18n.get(row.labelKey()));
         int value = font.width(value(row));
         labels = Math.max(labels, label);
         values = Math.max(values, value);
      }
      int width = Math.max(widest, labels > 0 ? labels + GAP + values : values) + 2 * PAD;
      int lines = rows.size() + (config.compact ? 0 : 1);
      int height = Math.max(1, lines) * (font.lineHeight + 1) + 2 * PAD - 1;
      return new int[] {width, height};
   }

   /**
    * Draws the panel where the config puts it and returns its box on the screen {x, y, width,
    * height} (scaled). {@code highlight} outlines it brightly (the edit screen).
    */
   static int[] draw(GuiGraphicsExtractor graphics, Font font, HudConfig config, HudLines.Data data, boolean highlight) {
      List<HudLines.Row> rows = HudLines.rows(data, config);
      int[] size = size(font, config, rows);
      int scaledWidth = Math.round(size[0] * config.scale);
      int scaledHeight = Math.round(size[1] * config.scale);
      int[] at = config.position(graphics.guiWidth(), graphics.guiHeight(), scaledWidth, scaledHeight);
      graphics.pose().pushMatrix();
      graphics.pose().translate(at[0], at[1]);
      graphics.pose().scale(config.scale, config.scale);
      int alpha = Math.round(config.opacity * 255.0F);
      if (alpha > 0) {
         graphics.fill(0, 0, size[0], size[1], alpha << 24 | 0x0E0F12);
         int border = Math.round(config.opacity * 0x50);
         graphics.outline(0, 0, size[0], size[1], border << 24 | 0xFFFFFF);
      }
      if (highlight) {
         graphics.outline(-1, -1, size[0] + 2, size[1] + 2, 0xFFFFFF55);
      }
      int y = PAD;
      int step = font.lineHeight + 1;
      if (!config.compact) {
         graphics.text(font, TITLE, PAD, y, 0xFF55FFFF, true);
         y += step;
      }
      for (HudLines.Row row : rows) {
         String value = value(row);
         if (row.labelKey() != null) {
            graphics.text(font, I18n.get(row.labelKey()), PAD, y, 0xFFAAAAAA, true);
            graphics.text(font, value, size[0] - PAD - font.width(value), y, 0xFF000000 | row.color(), true);
         } else {
            graphics.text(font, value, PAD, y, 0xFF000000 | row.color(), true);
         }
         y += step;
      }
      graphics.pose().popMatrix();
      return new int[] {at[0], at[1], scaledWidth, scaledHeight};
   }

   private static String value(HudLines.Row row) {
      return row.valueKey() != null ? I18n.get(row.valueKey()) : row.value() == null ? "" : row.value();
   }
}
