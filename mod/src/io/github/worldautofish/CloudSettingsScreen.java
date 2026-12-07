package io.github.worldautofish;

import io.github.worldautofish.cloud.CloudConfig;
import io.github.worldautofish.cloud.CloudLink;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * The online integration's settings: switch it on or off, the backend's address, pairing with a
 * code from the dashboard, the live connection status, disconnecting for now, revoking the
 * device's access, and the way to the HUD's settings. The device token is never shown; the
 * pairing code is cleared once used. No screenshot is taken while this screen is open.
 */
final class CloudSettingsScreen extends Screen {
   private final Screen parent;
   private final CloudBridge bridge;
   private EditBox urlBox;
   private EditBox codeBox;
   private Button enableButton;
   private Button connectButton;
   private Button pairButton;
   private Button unpairButton;
   private Button saveUrlButton;
   /** What the last action said, and whether it went wrong. */
   private String notice;
   private boolean noticeBad;
   private CompletableFuture<CloudLink.Result> pending;
   private String pendingWhat;
   private static boolean disconnectedByHand;

   CloudSettingsScreen(Screen parent) {
      super(Component.translatable("world_autofish.cloud.title"));
      this.parent = parent;
      this.bridge = CloudBridge.get();
   }

   @Override
   protected void init() {
      int w = 300;
      int left = this.width / 2 - w / 2;
      int y = 40;
      if (this.bridge == null) {
         this.notice = Component.translatable("world_autofish.cloud.unavailable").getString();
         this.noticeBad = true;
         this.addRenderableWidget(autoReplyButton(left, y + 40, w));
         this.addScheduleRow(left, y + 64, w);
         this.addRenderableWidget(breaksButton(left, y + 88, w));
         this.addRenderableWidget(powerSaverButton(left, y + 112, w));
         this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose()).bounds(left, this.height - 30, w, 20).build());
         return;
      }
      CloudLink link = this.bridge.link;
      this.enableButton = this.addRenderableWidget(Button.builder(this.enableLabel(), b -> {
         boolean on = !link.config().enabled();
         link.setEnabled(on);
         if (on && disconnectedByHand) {
            disconnectedByHand = false;
            link.start();
         }
         this.refresh();
      }).bounds(left, y, w, 20).build());
      y += 36;
      this.urlBox = new EditBox(this.font, left, y, w - 84, 20, Component.translatable("world_autofish.cloud.url"));
      this.urlBox.setMaxLength(200);
      this.urlBox.setValue(link.config().backendUrl());
      this.urlBox.setHint(Component.literal("https://autofish.example.com"));
      this.addRenderableWidget(this.urlBox);
      this.saveUrlButton = this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.cloud.save_url"), b -> {
         String problem = link.setBackendUrl(this.urlBox.getValue());
         if (problem == null) {
            this.urlBox.setValue(link.config().backendUrl());
            this.say(Component.translatable("world_autofish.cloud.url_saved").getString(), false);
         } else {
            this.say(problem, true);
         }
      }).bounds(left + w - 80, y, 80, 20).build());
      y += 36;
      this.codeBox = new EditBox(this.font, left, y, w - 84, 20, Component.translatable("world_autofish.cloud.code"));
      this.codeBox.setMaxLength(16);
      this.codeBox.setHint(Component.literal("XXXX-XXXX"));
      this.addRenderableWidget(this.codeBox);
      this.pairButton = this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.cloud.pair"), b -> this.pair()).bounds(
         left + w - 80, y, 80, 20).build());
      y += 46;
      int half = (w - 4) / 2;
      this.connectButton = this.addRenderableWidget(Button.builder(this.connectLabel(), b -> {
         if (disconnectedByHand) {
            disconnectedByHand = false;
            link.start();
            this.say(Component.translatable("world_autofish.cloud.connecting").getString(), false);
         } else {
            disconnectedByHand = true;
            link.stop();
            this.say(Component.translatable("world_autofish.cloud.disconnected").getString(), false);
         }
         this.refresh();
      }).bounds(left, y, half, 20).build());
      this.unpairButton = this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.cloud.unpair"), b -> {
         if (this.pending == null) {
            this.pending = link.unpair();
            this.pendingWhat = "unpair";
            this.say(Component.translatable("world_autofish.cloud.unpairing").getString(), false);
         }
      }).bounds(left + half + 4, y, half, 20).build());
      y += 24;
      this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.cloud.hud"), b -> this.minecraft.gui.setScreen(new HudEditScreen(this)))
         .bounds(left, y, half, 20).build());
      this.addRenderableWidget(autoReplyButton(left + half + 4, y, half));
      y += 24;
      this.addScheduleRow(left, y, w);
      y += 24;
      this.addRenderableWidget(breaksButton(left, y, half));
      this.addRenderableWidget(powerSaverButton(left + half + 4, y, half));
      y += 24;
      this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose()).bounds(left, y, w, 20).build());
      this.refresh();
   }

   /** "Stop after" (a button that cycles the choices) and "Stop at" (a time box with Set). */
   private void addScheduleRow(int left, int y, int w) {
      int half = (w - 4) / 2;
      this.addRenderableWidget(Button.builder(stopAfterLabel(), b -> {
         RunSchedule.cycleStopAfter();
         b.setMessage(stopAfterLabel());
      }).bounds(left, y, half, 20).build());
      EditBox at = new EditBox(this.font, left + half + 4, y, half - 44, 20, Component.translatable("world_autofish.schedule.at"));
      at.setMaxLength(5);
      at.setValue(RunSchedule.clock(RunSchedule.stopAtMinute()));
      at.setHint(Component.translatable("world_autofish.schedule.at_hint"));
      this.addRenderableWidget(at);
      this.addRenderableWidget(Button.builder(Component.translatable("world_autofish.schedule.set"), b -> {
         String problem = RunSchedule.setStopAt(at.getValue());
         if (problem == null) {
            at.setValue(RunSchedule.clock(RunSchedule.stopAtMinute()));
            this.say(RunSchedule.stopAtMinute() < 0
               ? Component.translatable("world_autofish.schedule.at_off").getString()
               : Component.translatable("world_autofish.schedule.at_saved", RunSchedule.clock(RunSchedule.stopAtMinute())).getString(), false);
         } else {
            this.say(problem, true);
         }
      }).bounds(left + w - 40, y, 40, 20).build());
   }

   private static Button breaksButton(int left, int y, int w) {
      return Button.builder(breaksLabel(), b -> {
         RunSchedule.toggleBreaks();
         b.setMessage(breaksLabel());
      }).bounds(left, y, w, 20).build();
   }

   /** The power saver switch (lowest video settings while the routine runs). */
   private static Button powerSaverButton(int left, int y, int w) {
      return Button.builder(powerSaverLabel(), b -> {
         PowerSaver.setEnabled(!PowerSaver.enabled());
         b.setMessage(powerSaverLabel());
      }).bounds(left, y, w, 20).build();
   }

   private static Component powerSaverLabel() {
      return Component.translatable(PowerSaver.enabled() ? "world_autofish.powersaver.on" : "world_autofish.powersaver.off");
   }

   private static Component breaksLabel() {
      return Component.translatable(RunSchedule.breaks() ? "world_autofish.schedule.breaks_on" : "world_autofish.schedule.breaks_off");
   }

   private static Component stopAfterLabel() {
      int min = RunSchedule.stopAfterMin();
      return min <= 0
         ? Component.translatable("world_autofish.schedule.after_off")
         : Component.translatable("world_autofish.schedule.after", RunSchedule.duration(min));
   }

   /** The auto-reply switch: works with or without the website. */
   private static Button autoReplyButton(int left, int y, int w) {
      return Button.builder(autoReplyLabel(), b -> {
         AutoReply.setEnabled(!AutoReply.enabled());
         b.setMessage(autoReplyLabel());
      }).bounds(left, y, w, 20).build();
   }

   private static Component autoReplyLabel() {
      return Component.translatable(AutoReply.enabled() ? "world_autofish.autoreply.on" : "world_autofish.autoreply.off");
   }

   private void pair() {
      if (this.pending != null || this.bridge == null) {
         return;
      }
      CloudLink link = this.bridge.link;
      if (link.config().backendUrl().isEmpty()) {
         String problem = link.setBackendUrl(this.urlBox.getValue());
         if (problem != null) {
            this.say(problem, true);
            return;
         }
      }
      String code = this.codeBox.getValue().trim();
      if (code.isEmpty()) {
         this.say(Component.translatable("world_autofish.cloud.code_missing").getString(), true);
         return;
      }
      this.pending = link.pair(code, CloudBridge.deviceName(this.minecraft));
      this.pendingWhat = "pair";
      this.codeBox.setValue("");
      this.say(Component.translatable("world_autofish.cloud.pairing").getString(), false);
      this.refresh();
   }

   @Override
   public void tick() {
      super.tick();
      if (this.pending != null && this.pending.isDone()) {
         CloudLink.Result result = this.pending.getNow(new CloudLink.Result(false, "No answer."));
         this.pending = null;
         this.say(result.message(), !result.ok());
         if (result.ok() && "pair".equals(this.pendingWhat) && disconnectedByHand && this.bridge != null) {
            disconnectedByHand = false;
            this.bridge.link.start();
         }
         this.pendingWhat = null;
      }
      this.refresh();
   }

   private void refresh() {
      if (this.bridge == null || this.enableButton == null) {
         return;
      }
      CloudConfig config = this.bridge.link.config();
      this.enableButton.setMessage(this.enableLabel());
      this.connectButton.setMessage(this.connectLabel());
      this.connectButton.active = config.enabled() && config.paired();
      this.unpairButton.active = config.paired() && this.pending == null;
      this.pairButton.active = this.pending == null;
      this.saveUrlButton.active = !config.paired();
      this.urlBox.setEditable(!config.paired());
   }

   private Component enableLabel() {
      boolean on = this.bridge != null && this.bridge.link.config().enabled();
      return Component.translatable("world_autofish.cloud.enabled").append(": ").append(on ? CommonComponents.OPTION_ON : CommonComponents.OPTION_OFF);
   }

   private Component connectLabel() {
      return Component.translatable(disconnectedByHand ? "world_autofish.cloud.connect" : "world_autofish.cloud.disconnect");
   }

   private void say(String text, boolean bad) {
      this.notice = text;
      this.noticeBad = bad;
   }

   @Override
   public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
      super.extractRenderState(graphics, mouseX, mouseY, partialTick);
      int w = 300;
      int left = this.width / 2 - w / 2;
      graphics.centeredText(this.font, this.title, this.width / 2, 15, 0xFFFFFFFF);
      if (this.bridge != null) {
         CloudLink link = this.bridge.link;
         CloudConfig config = link.config();
         graphics.text(this.font, Component.translatable("world_autofish.cloud.url"), left, 66, 0xFFAAAAAA);
         graphics.text(this.font, Component.translatable(config.paired() ? "world_autofish.cloud.code_paired" : "world_autofish.cloud.code"), left, 102,
            0xFFAAAAAA);
         long now = System.currentTimeMillis();
         CloudLink.Status status = link.status();
         String state = disconnectedByHand ? Component.translatable("world_autofish.cloud.disconnected_state").getString() : status.text(now);
         int color = 0xFF000000 | HudLines.connectionColor(disconnectedByHand ? "disabled" : CloudBridge.connectionWord(status.state()));
         String paired = config.paired()
            ? Component.translatable("world_autofish.cloud.paired_as", config.deviceName() == null ? "-" : config.deviceName()).getString()
            : Component.translatable(config.revoked() ? "world_autofish.cloud.revoked" : "world_autofish.cloud.not_paired").getString();
         graphics.text(this.font, this.font.plainSubstrByWidth(Component.translatable("world_autofish.cloud.status").getString() + ": " + state, w), left, 136, color);
         graphics.text(this.font, this.font.plainSubstrByWidth(paired, w), left, 146, 0xFFAAAAAA);
      }
      if (this.notice != null) {
         graphics.textWithWordWrap(this.font, Component.literal(this.notice), left, this.bridge == null ? 188 : 280, w, this.noticeBad ? 0xFFFF5555 : 0xFF55FF55);
      }
   }

   @Override
   public void onClose() {
      this.minecraft.gui.setScreen(this.parent);
   }

   @Override
   public boolean isPauseScreen() {
      return false;
   }
}
