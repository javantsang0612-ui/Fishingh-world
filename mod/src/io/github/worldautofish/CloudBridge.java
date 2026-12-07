package io.github.worldautofish;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants.Type;
import com.mojang.blaze3d.platform.NativeImage;
import io.github.worldautofish.cloud.ChatLines;
import io.github.worldautofish.cloud.CloudConfig;
import io.github.worldautofish.cloud.CloudLink;
import io.github.worldautofish.cloud.CloudLog;
import io.github.worldautofish.cloud.CloudSettings;
import io.github.worldautofish.cloud.EventBuffer;
import io.github.worldautofish.cloud.ProfitTracker;
import io.github.worldautofish.cloud.RateLimiter;
import io.github.worldautofish.cloud.RemoteCommand;
import io.github.worldautofish.cloud.ScoreboardLines;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.TeamColor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The game side of World Autofish Cloud: ties the autofishing routine to the cloud package
 * (CloudLink, ProfitTracker). Once a second it reads the game (the routine's state, the sidebar,
 * the inventory) on the client thread and hands immutable copies to the link; it turns what
 * happens (starts, stops, sales, catches, island changes, chat) into events; it runs the
 * dashboard's commands through {@link CommandRunner}; it takes screenshots of the game's own
 * framebuffer; it feeds the HUD.
 *
 * <p>Everything here runs on the client thread, apart from the link's own threads (network, disk,
 * JPEG encoding). Every entry point catches its own problems: a fault in the integration must
 * never stop the fishing. Without a backend, or unpaired, the routine fishes exactly as before;
 * the statistics and the HUD still work.
 */
public final class CloudBridge {
   private static final Logger LOGGER = LoggerFactory.getLogger("World Autofish Cloud");
   /** config/world_autofish/cloud: the link's config, the event buffer and the profit tracker. */
   static final String DIR = "world_autofish";
   /** A server transfer counts as an island change when the new connection comes this soon after it. */
   private static final long TRANSFER_MS = 90_000L;
   /** One island change at most this often (a transfer and a level change are the same trip). */
   private static final long ISLAND_DEBOUNCE_MS = 30_000L;
   /** A "Sold n fish" chat line this close to the end of a sale is that sale. */
   private static final long SOLD_LINE_MS = 60_000L;
   private static final long INVENTORY_FULL_EVERY_MS = 5 * 60_000L;
   /** Vanilla's sidebar order: highest score first, then by name. */
   private static final Comparator<PlayerScoreEntry> SIDEBAR_ORDER = Comparator.comparing(PlayerScoreEntry::value)
      .reversed()
      .thenComparing(PlayerScoreEntry::owner, String.CASE_INSENSITIVE_ORDER);

   private static CloudBridge instance;

   final ModControl control;
   final Path folder;
   final CloudLink link;
   final ProfitTracker tracker;
   final HudConfig hud;
   private final Path hudFile;
   private final CommandRunner runner;
   private final ScreenshotSchedule shots = new ScreenshotSchedule();
   private final ChatEarnings earnings = new ChatEarnings();
   /** Chat lines forwarded to the backend: a flood of chat must not swamp the link. */
   private final RateLimiter chatLimiter = new RateLimiter(4.0, 40);
   private final ConcurrentLinkedQueue<Runnable> clientTasks = new ConcurrentLinkedQueue<>();
   private final KeyMapping hudKey;
   private final KeyMapping settingsKey;

   // What the routine is doing, as last seen.
   private boolean paused;
   private boolean wasRunning;
   private String lastStatus = "off";
   private String error;
   private String endReason;
   private String lastStopText;
   /** Set by the bridge around its own stops ("dashboard", "pause", "restart"), and by the F8 / F9 keys ("game"). */
   private String stopKind;
   private boolean stopAskedInGame;
   /** A sale started by hand while autofishing was off (the sell key, the control page) is under way; salesFinished when it began. */
   private boolean saleOnly;
   private long saleOnlySales;
   private String lastMessage;
   private long lastMessageAt;
   private String lastForwardedMod;
   private long lastForwardedModAt;
   private int chatDropped;

   // Connection and island.
   private Object lastConnection;
   private boolean connected;
   private volatile long transferAt;
   private long lastIslandChangeAt;
   private String dockedName;
   private long dockedAt;
   private String server;

   // Sales.
   private long salesFinished;
   private int lastSaleCount;
   private long soldLineAt;
   private long soldFallbackAt;
   private long inventoryFullAt;

   // Once a second.
   private long nextSecondAt;
   private CloudState.Game game = CloudState.Game.outside("OFF", false, false, "Off", null, 0L, null);
   private ScoreboardLines.Reading board;
   private HudLines.Data hudData;
   private boolean settingsSeen;

   // Screenshots.
   private Capture capture;
   /** While true the HUD is not drawn, so a screenshot does not show it. */
   volatile boolean hideHudForCapture;
   /** Frames drawn without the HUD since a capture began. */
   volatile int framesWithoutHud;
   private String screenshotProblem;

   /** A screenshot on its way: asked for, captured, encoded and uploaded. */
   private static final class Capture {
      final String reason;
      final String commandId;
      final long askedAt;
      int ticks;
      boolean grabbed;

      Capture(String reason, String commandId, long askedAt) {
         this.reason = reason;
         this.commandId = commandId;
         this.askedAt = askedAt;
      }
   }

   private CloudBridge(ModControl control, Path folder, CloudLink link, ProfitTracker tracker, HudConfig hud, Path hudFile, KeyMapping hudKey,
      KeyMapping settingsKey) {
      this.control = control;
      this.folder = folder;
      this.link = link;
      this.tracker = tracker;
      this.hud = hud;
      this.hudFile = hudFile;
      this.hudKey = hudKey;
      this.settingsKey = settingsKey;
      this.runner = new CommandRunner(new Host(), new CommandRunner.Reporter() {
         @Override
         public void executing(String id, String message) {
            CloudBridge.this.link.commandExecuting(id, message);
         }

         @Override
         public void completed(String id, String message) {
            CloudBridge.this.link.commandCompleted(id, message);
         }

         @Override
         public void failed(String id, String message) {
            CloudBridge.this.link.commandFailed(id, message);
         }
      });
   }

   /** The bridge, or null when the integration could not be set up (the routine then works as before). */
   static CloudBridge get() {
      return instance;
   }

   // ---------------------------------------------------------------- Starting and stopping

   /**
    * Sets the integration up while the mod starts: reads its files under
    * {@code config/world_autofish/cloud}, opens the profit tracker, starts the link (it connects
    * only when switched on and paired), registers the HUD and the two keys. A problem here is
    * logged and leaves the integration off; the routine is not affected.
    */
   static void init(Path configDir, ModControl control, KeyMapping.Category category) {
      try {
         CloudLog.setSink((level, message) -> {
            if (level == CloudLog.Level.WARN) {
               LOGGER.warn(message);
            } else {
               LOGGER.info(message);
            }
         });
         Path folder = configDir.resolve(DIR);
         Path cloud = folder.resolve("cloud");
         Files.createDirectories(cloud);
         long now = System.currentTimeMillis();
         CloudConfig config = CloudConfig.load(cloud.resolve(CloudConfig.FILE_NAME));
         EventBuffer buffer = EventBuffer.open(cloud.resolve(EventBuffer.FILE_NAME));
         ProfitTracker tracker = ProfitTracker.open(cloud.resolve(ProfitTracker.FILE_NAME), now);
         CloudLink link = new CloudLink(config, buffer, ModVersion.VERSION, tracker.trackerId());
         tracker.setWriter(link.diskExecutor());
         tracker.setEarningsSource(link.settings().earningsSource());
         Path hudFile = folder.resolve(HudConfig.FILE_NAME);
         HudConfig hud = HudConfig.load(hudFile);
         KeyMapping hudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.world_autofish.hud", Type.KEYSYM, 299, category));
         KeyMapping settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.world_autofish.cloud", Type.KEYSYM, 301, category));
         CloudBridge bridge = new CloudBridge(control, folder, link, tracker, hud, hudFile, hudKey, settingsKey);
         tracker.setListener(bridge.new TrackerListener());
         HudElementRegistry.attachElementAfter(VanillaHudElements.CHAT, Identifier.fromNamespaceAndPath("world_autofish", "stats"), new CloudHud(bridge));
         instance = bridge;
         link.start();
         bridge.activity("mod_started", "info", "World Autofish " + ModVersion.VERSION + " started.", null);
      } catch (Throwable t) {
         LOGGER.warn("World Autofish Cloud could not be set up; autofishing works without it. {}", CloudLog.describe(t));
         instance = null;
      }
   }

   /** Minecraft is closing: the open session ends, the statistics and the unsent events are written. */
   static void shutdown(Minecraft mc) {
      CloudBridge bridge = instance;
      if (bridge == null) {
         return;
      }
      try {
         long now = System.currentTimeMillis();
         if (bridge.tracker.sessionOpen()) {
            bridge.tracker.endSession(now, "Minecraft closed");
         }
         bridge.tracker.flush(now);
      } catch (Throwable t) {
         LOGGER.warn("Could not save the statistics: {}", CloudLog.describe(t));
      }
      try {
         bridge.link.close(2000L);
      } catch (Throwable t) {
         // Closing anyway.
      }
   }

   // ---------------------------------------------------------------- Hooks from the routine (client thread)

   /** Every client tick, after the routine's own tick. */
   static void tick(Minecraft mc) {
      CloudBridge bridge = instance;
      if (bridge == null) {
         return;
      }
      try {
         bridge.update(mc);
      } catch (Throwable t) {
         LOGGER.warn("World Autofish Cloud hit a problem: {}", CloudLog.describe(t));
      } finally {
         bridge.stopAskedInGame = false;
      }
   }

   /** The routine showed a message (the action bar text). */
   static void onModMessage(String text) {
      CloudBridge bridge = instance;
      if (bridge != null && text != null) {
         try {
            bridge.modMessage(text);
         } catch (Throwable t) {
            // Never in the way of the routine.
         }
      }
   }

   /** The F8 or F9 key (or the control page) is about to switch autofishing off. */
   static void stopAskedInGame() {
      CloudBridge bridge = instance;
      if (bridge != null) {
         bridge.stopAskedInGame = true;
      }
   }

   /**
    * The routine stopped. {@code wasFishing}: it was fishing (not off, not mining) before;
    * {@code retrying}: it starts again by itself after a wait.
    */
   static void onStopped(String text, boolean wasFishing, boolean retrying) {
      CloudBridge bridge = instance;
      if (bridge != null) {
         try {
            bridge.stopped(text, wasFishing, retrying);
         } catch (Throwable t) {
            // Never in the way of the routine.
         }
      }
   }

   /** The server is moving the player to another server (an island change by transfer or proxy). */
   static void onServerTransfer() {
      CloudBridge bridge = instance;
      if (bridge != null) {
         bridge.transferAt = System.currentTimeMillis();
      }
   }

   /** The routine saw the player arrive on another island in the same connection. */
   static void onIslandChanged() {
      CloudBridge bridge = instance;
      if (bridge != null) {
         try {
            bridge.islandChange(System.currentTimeMillis());
         } catch (Throwable t) {
            // Never in the way of the routine.
         }
      }
   }

   /** A sale is over: {@code sold} fish left the inventory. */
   static void onSaleFinished(int sold) {
      CloudBridge bridge = instance;
      if (bridge != null) {
         try {
            bridge.saleFinished(sold);
         } catch (Throwable t) {
            // Never in the way of the routine.
         }
      }
   }

   /** The inventory is nearly full and the routine goes to sell by itself. */
   static void onAutoSell(int freeSlots, int fish) {
      CloudBridge bridge = instance;
      if (bridge != null) {
         try {
            bridge.activity("inventory_full", "info", "Inventory nearly full (" + freeSlots + " free slots): going to sell " + fish + " fish.", null);
         } catch (Throwable t) {
            // Never in the way of the routine.
         }
      }
   }

   /** A player's chat line. */
   static void onPlayerChat(Component text, String sender) {
      CloudBridge bridge = instance;
      if (bridge != null && text != null) {
         try {
            bridge.forward(text, "player", sender);
         } catch (Throwable t) {
            // Never in the way of the game.
         }
      }
   }

   /** A server (system) chat line, not an action bar text. */
   static void onServerMessage(Component text) {
      CloudBridge bridge = instance;
      if (bridge != null && text != null) {
         try {
            bridge.serverLine(text.getString());
            bridge.forward(text, "system", null);
         } catch (Throwable t) {
            // Never in the way of the game.
         }
      }
   }

   // ---------------------------------------------------------------- The tick

   private void update(Minecraft mc) {
      long now = System.currentTimeMillis();
      for (Runnable task = this.clientTasks.poll(); task != null; task = this.clientTasks.poll()) {
         task.run();
      }
      this.keys(mc);
      boolean world = this.control.inWorld();
      this.connection(mc, world, now);

      // On the way to another island the routine is off for a moment but carries on there: no start, no stop.
      boolean moving = CloudState.betweenServers(world, this.control.sessionOn());
      boolean running = moving ? this.wasRunning : CloudState.running(this.control.phase());
      if (running && !this.saleOnly && (!this.wasRunning || this.paused)) {
         String start = CloudState.startActivity(this.control.sessionOn(), this.paused, this.lastStatus);
         if (start == null) {
            // A sale started by hand while autofishing was off: not a fishing start, and its end is no problem.
            this.saleOnly = true;
            this.saleOnlySales = this.salesFinished;
         } else {
            this.error = null;
            this.endReason = null;
            switch (start) {
               case "resumed" -> {
                  this.paused = false;
                  this.tracker.setPaused(now, false);
                  this.activity("resumed", "info", "Autofishing resumed.", null);
               }
               case "retry" -> this.activity("retry", "info", "Starting again by itself.", null);
               default -> this.activity("fishing_started", "info", "Autofishing started.", null);
            }
         }
      }
      this.sessionEdges(world, now);

      CloudSettings changed = this.link.pollSettingsChange();
      if (changed != null) {
         this.tracker.setEarningsSource(changed.earningsSource());
         if (this.settingsSeen) {
            this.activity("settings", "info", "New settings from the dashboard are in use.", null);
         }
         this.settingsSeen = true;
      }

      this.runner.tick();
      for (int i = 0; i < 4; i++) {
         RemoteCommand command = this.link.pollCommand();
         if (command == null) {
            break;
         }
         this.runner.accept(command);
      }

      this.captureTick(mc, world, now);
      if (now >= this.nextSecondAt) {
         this.nextSecondAt = now + 1000L;
         this.everySecond(mc, world, now);
      }
      if (!CloudState.betweenServers(world, this.control.sessionOn())) {
         this.wasRunning = CloudState.running(this.control.phase());
         this.lastStatus = CloudState.status(this.control.phase(), this.control.retrying(), this.paused, this.error != null);
      }
      if (!this.wasRunning) {
         this.saleOnly = false;
      }
   }

   private void keys(Minecraft mc) {
      while (this.hudKey.consumeClick()) {
         this.hud.visible = !this.hud.visible;
         this.saveHud();
      }
      while (this.settingsKey.consumeClick()) {
         if (mc.gui.screen() == null) {
            mc.gui.setScreen(new CloudSettingsScreen(null));
         }
      }
   }

   /** Joining, leaving and moving between servers. */
   private void connection(Minecraft mc, boolean world, long now) {
      Object current = world ? mc.getConnection() : null;
      if (current != this.lastConnection) {
         if (current != null) {
            ServerData data = mc.getCurrentServer();
            this.server = data == null ? null : data.ip;
            boolean transfer = this.transferAt != 0L && now - this.transferAt < TRANSFER_MS && this.connected;
            this.transferAt = 0L;
            if (transfer) {
               this.islandChange(now);
            } else {
               this.tracker.freshConnection(now);
               this.activity("mc_connected", "info", this.server == null ? "Joined a world." : "Joined " + this.server + ".", null);
            }
            this.connected = true;
         } else if (this.connected && (this.transferAt == 0L || now - this.transferAt >= TRANSFER_MS)) {
            this.leftServer(now);
         }
         this.lastConnection = current;
      } else if (current == null && this.connected && this.transferAt != 0L && now - this.transferAt >= TRANSFER_MS) {
         // The move to another server never finished.
         this.transferAt = 0L;
         this.leftServer(now);
      }
   }

   private void leftServer(long now) {
      this.connected = false;
      this.tracker.disconnected(now);
      if (this.paused) {
         this.paused = false;
      }
      if (this.tracker.sessionOpen() && this.endReason == null) {
         this.endReason = "Disconnected from the server";
      }
      this.activity("mc_disconnected", "warn", "Disconnected from the server.", null);
   }

   /** A session is open while autofishing is switched on, or paused. */
   private void sessionEdges(boolean world, long now) {
      boolean wanted = this.control.sessionOn() || this.paused;
      if (wanted && !this.tracker.sessionOpen()) {
         this.tracker.startSession(now);
         this.endReason = null;
         // A stop of an earlier session is no reason for this one's end.
         this.lastStopText = null;
      } else if (!wanted && this.tracker.sessionOpen()) {
         String reason = CloudState.endReason(this.endReason, world, this.lastStopText);
         this.tracker.endSession(now, reason);
         this.endReason = null;
      }
   }

   private void everySecond(Minecraft mc, boolean world, long now) {
      String phase = this.control.phase();
      boolean retrying = this.control.retrying();
      String detail = this.paused && "OFF".equals(phase) ? "Paused" : this.control.doing();
      if (CloudState.betweenServers(world, this.control.sessionOn())) {
         // Still switched on: it looks for the water once the other island is there.
         phase = CloudState.phaseBetweenServers(phase, retrying);
         detail = retrying ? detail : "Moving to another island";
      }
      if (world) {
         int free = this.control.freeSlots();
         String island = this.control.island();
         if (island == null && this.dockedName != null && now - this.dockedAt < 10 * 60_000L) {
            island = this.dockedName;
         }
         String kind = this.control.voidIsland() ? "void" : this.control.island() != null ? "shore" : null;
         String player = mc.player == null ? null : mc.player.getName().getString();
         this.game = new CloudState.Game(true, this.server, player, phase, retrying, this.paused, detail, this.lastMessage, this.lastMessageAt,
            this.error, island, kind, 36 - free, 36, this.control.fishCount());
         CloudSettings settings = this.link.settings();
         this.board = readSidebar(mc, settings.moneyLabel(), settings.tokenLabel());
         if (this.board != null) {
            this.tracker.reading(now, this.board.money(), this.board.tokens(), this.board.moneyLine(), this.board.tokenLine());
         }
      } else {
         this.game = CloudState.Game.outside(phase, retrying, this.paused, detail, this.lastMessage, this.lastMessageAt, this.error);
         this.board = null;
      }
      this.tracker.tick(now, CloudState.active(phase, this.paused));

      CloudSettings settings = this.link.settings();
      this.shots.world(now, world);
      // Only while the link to the website is up: with it off, unpaired or disconnected by hand nothing is captured at all.
      boolean autoShots = CloudState.autoScreenshots(settings.autoScreenshots(), this.link.isStarted(), this.link.config().enabled(),
         this.link.config().paired());
      if (world && this.capture == null && this.shots.due(now, autoShots, settings.screenshotIntervalSec())) {
         this.screenshotProblem = this.requestScreenshot("auto", null, now);
         if (this.screenshotProblem != null) {
            this.shots.retrySoon(now, settings.screenshotIntervalSec());
         }
      }

      ProfitTracker.SessionRecord session = this.tracker.session(now);
      this.link.publishState(CloudState.state(this.game, session, this.tracker.totals(), this.tracker.lastCatchAt(), settings.autoScreenshots(),
         settings.screenshotIntervalSec(), this.shots.lastAt(), this.board, this.tracker.earningsSource()));
      this.hudData = this.hudData(now, session, settings);
   }

   private HudLines.Data hudData(long now, ProfitTracker.SessionRecord open, CloudSettings settings) {
      ProfitTracker.SessionRecord shown = open != null ? open : this.tracker.lastSession(now);
      ProfitTracker.Rates rates = this.tracker.rates(now);
      BigDecimal money = shown == null ? BigDecimal.ZERO : shown.money();
      BigDecimal tokens = shown == null ? BigDecimal.ZERO : shown.tokens();
      return new HudLines.Data(
         this.game.status(), open != null, shown == null ? -1L : shown.durationSec(), money, tokens, settings.combined(money, tokens),
         open != null ? rates.moneyPerHour() : rates.rollingMoneyPerHour(), open != null ? rates.tokensPerHour() : rates.rollingTokensPerHour(),
         shown == null ? 0L : shown.fish(), shown == null ? 0L : shown.sold(), this.game.invUsed(), this.game.invTotal(),
         connectionWord(this.link.status().state()));
   }

   static String connectionWord(CloudLink.State state) {
      return switch (state) {
         case CONNECTED -> "connected";
         case CONNECTING -> "connecting";
         case OFFLINE -> "offline";
         case REVOKED -> "revoked";
         case NOT_PAIRED -> "unpaired";
         case DISABLED -> "disabled";
      };
   }

   /** What the HUD shows; null before the first second. */
   HudLines.Data hudData() {
      return this.hudData;
   }

   // ---------------------------------------------------------------- The sidebar

   /**
    * The sidebar as the player sees it: the objective in the player's team colour slot, else the
    * sidebar slot; its lines in vanilla's order (highest score first, then by name, at most 15),
    * each with its team's prefix and suffix. The score numbers on the right are left out: servers
    * use them for ordering, not as values. Null when there is no sidebar.
    */
   static ScoreboardLines.Reading readSidebar(Minecraft mc, String moneyLabel, String tokenLabel) {
      if (mc.level == null || mc.player == null) {
         return null;
      }
      Scoreboard scoreboard = mc.level.getScoreboard();
      Objective objective = null;
      PlayerTeam own = scoreboard.getPlayersTeam(mc.player.getScoreboardName());
      if (own != null) {
         Optional<TeamColor> color = own.getColor();
         if (color.isPresent()) {
            objective = scoreboard.getDisplayObjective(color.get().displaySlot());
         }
      }
      if (objective == null) {
         objective = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR);
      }
      if (objective == null) {
         return null;
      }
      List<PlayerScoreEntry> entries = scoreboard.listPlayerScores(objective).stream()
         .filter(entry -> !entry.isHidden())
         .sorted(SIDEBAR_ORDER)
         .limit(15L)
         .toList();
      List<String> lines = new ArrayList<>(entries.size());
      for (PlayerScoreEntry entry : entries) {
         PlayerTeam team = scoreboard.getPlayersTeam(entry.owner());
         lines.add(PlayerTeam.formatNameForTeam(team, entry.ownerName()).getString());
      }
      return ScoreboardLines.read(objective.getDisplayName().getString(), lines, moneyLabel, tokenLabel);
   }

   /** What the tracker read from the sidebar last second; null when none. */
   ScoreboardLines.Reading board() {
      return this.board;
   }

   // ---------------------------------------------------------------- What happened

   private void modMessage(String text) {
      long now = System.currentTimeMillis();
      this.lastMessage = text;
      this.lastMessageAt = now;
      if (!this.forwarding()) {
         return;
      }
      if (text.equals(this.lastForwardedMod) && now - this.lastForwardedModAt < 30_000L) {
         return;
      }
      this.lastForwardedMod = text;
      this.lastForwardedModAt = now;
      if (this.chatLimiter.tryAcquire(System.nanoTime() / 1_000_000L)) {
         this.link.event("chat", now, ChatSpans.modLine(text));
      } else {
         this.chatDropped++;
      }
   }

   private void stopped(String text, boolean wasFishing, boolean retrying) {
      String kind = this.stopKind != null ? this.stopKind : this.stopAskedInGame ? "game" : null;
      this.stopAskedInGame = false;
      boolean wasOn = wasFishing || "retrying".equals(this.lastStatus) || "paused".equals(this.lastStatus);
      if (!wasOn) {
         return;
      }
      if (this.saleOnly && kind == null && this.salesFinished != this.saleOnlySales) {
         // A sale started by hand while autofishing was off is over: autofishing neither stopped
         // nor went wrong (the "sold" activity told the rest).
         this.saleOnly = false;
         this.error = null;
         return;
      }
      this.lastStopText = text;
      switch (kind == null ? "" : kind) {
         case "dashboard" -> {
            this.error = null;
            this.endReason = "Stopped from the dashboard";
            this.activity("fishing_stopped", "info", "Autofishing stopped from the dashboard.", null);
         }
         case "pause" -> {
            this.error = null;
            this.activity("paused", "info", "Autofishing paused from the dashboard.", null);
         }
         case "restart" -> {
            this.error = null;
            this.activity("retry", "info", "Restarting from the dashboard: starting over from the island's landing.", null);
         }
         case "game" -> {
            this.error = null;
            this.endReason = "Stopped in game";
            this.activity("fishing_stopped", "info", "Autofishing stopped in game.", null);
         }
         default -> {
            this.error = text;
            if (retrying) {
               this.activity("retry", "warn", text, null);
            } else {
               this.endReason = text;
               this.activity("error", "error", text, null);
            }
         }
      }
   }

   private void islandChange(long now) {
      if (this.lastIslandChangeAt != 0L && now - this.lastIslandChangeAt < ISLAND_DEBOUNCE_MS) {
         return;
      }
      this.lastIslandChangeAt = now;
      this.tracker.islandChanged(now);
      boolean named = this.dockedName != null && Math.abs(now - this.dockedAt) < 3 * 60_000L;
      JsonObject extra = new JsonObject();
      extra.addProperty("island", named ? this.dockedName : null);
      this.activity("island_changed", "info", named ? "Arrived at " + this.dockedName + "." : "Moved to another island.", extra);
   }

   private void saleFinished(int sold) {
      long now = System.currentTimeMillis();
      this.salesFinished++;
      this.lastSaleCount = sold;
      if (sold > 0 && (this.soldLineAt == 0L || now - this.soldLineAt > SOLD_LINE_MS)) {
         // The server said nothing about this sale in the chat: count what left the inventory.
         this.soldFallbackAt = now;
         this.tracker.sold(now, sold);
         JsonObject extra = new JsonObject();
         extra.addProperty("count", sold);
         this.activity("sold", "info", "Sold " + sold + " fish.", extra);
      }
   }

   /** A server message: catches, sales, earnings, a full inventory, the ship's news. */
   private void serverLine(String raw) {
      ChatLines.Line line = ChatLines.parse(raw);
      if (line == null) {
         return;
      }
      long now = System.currentTimeMillis();
      switch (line) {
         case ChatLines.Caught caught -> this.tracker.caught(now, 1);
         case ChatLines.Trawler trawler -> this.tracker.caught(now, (int)Math.min(Integer.MAX_VALUE, trawler.count()));
         case ChatLines.Sold sold -> {
            this.soldLineAt = now;
            if (this.soldFallbackAt == 0L || now - this.soldFallbackAt > 15_000L) {
               this.tracker.sold(now, (int)Math.min(Integer.MAX_VALUE, sold.count()));
            }
            ChatEarnings.Gain gain = this.earnings.sold(now, sold.money(), sold.tokens());
            this.tracker.chatGain(now, gain.money(), gain.tokens());
            JsonObject extra = new JsonObject();
            extra.addProperty("count", sold.count());
            extra.addProperty("money", sold.money().toPlainString());
            extra.addProperty("tokens", sold.tokens() == null ? null : sold.tokens().toPlainString());
            this.activity("sold", "info", io.github.worldautofish.cloud.Amounts.clean(raw), extra);
         }
         case ChatLines.MoneyGained money -> this.tracker.chatGain(now, this.earnings.money(now, money.amount()), null);
         case ChatLines.TokensGained tokens -> this.tracker.chatGain(now, null, this.earnings.tokens(now, tokens.amount()));
         case ChatLines.InventoryFull full -> {
            if (this.inventoryFullAt == 0L || now - this.inventoryFullAt > INVENTORY_FULL_EVERY_MS) {
               this.inventoryFullAt = now;
               this.activity("inventory_full", "warn", "Inventory full: catches are dropping at your feet.", null);
            }
         }
         case ChatLines.IslandChanged island -> {
            if (island.docked()) {
               this.dockedName = island.island();
               this.dockedAt = now;
            }
         }
      }
   }

   private boolean forwarding() {
      return this.link.settings().forwardChat() && this.link.config().enabled() && this.link.config().paired();
   }

   /** Sends a chat line to the backend with its formatting, within the rate limit. */
   private void forward(Component text, String kind, String sender) {
      if (!this.forwarding()) {
         return;
      }
      long mono = System.nanoTime() / 1_000_000L;
      if (!this.chatLimiter.tryAcquire(mono)) {
         this.chatDropped++;
         return;
      }
      long now = System.currentTimeMillis();
      if (this.chatDropped > 0) {
         ChatSpans note = new ChatSpans();
         note.add("(" + this.chatDropped + " chat lines were not sent to the dashboard: too many at once.)", 0xAAAAAA, false, true, false, false, false);
         this.chatDropped = 0;
         this.link.event("chat", now, note.toEvent("mod", null));
      }
      ChatSpans spans = new ChatSpans();
      text.visit((Style style, String piece) -> {
         TextColor color = style.getColor();
         spans.add(piece, color == null ? -1 : color.getValue(), style.isBold(), style.isItalic(), style.isUnderlined(), style.isStrikethrough(),
            style.isObfuscated());
         return Optional.empty();
      }, Style.EMPTY);
      if (!spans.text().isBlank()) {
         this.link.event("chat", now, spans.toEvent(kind, sender));
      }
   }

   void activity(String kind, String level, String text, JsonObject extra) {
      this.link.event("activity", CloudState.activity(kind, level, text, extra));
   }

   /** Hands the tracker's news to the link, with what the game side knows. Called on the client thread. */
   private final class TrackerListener implements ProfitTracker.Listener {
      @Override
      public void sample(ProfitTracker.Sample sample) {
         CloudBridge.this.link.event("sample", sample.ts(), CloudState.sample(sample, CloudBridge.this.game));
      }

      @Override
      public void session(ProfitTracker.SessionRecord record) {
         CloudBridge.this.link.event("session", record.ts(), record.toEventJson());
      }

      @Override
      public void activity(ProfitTracker.Activity activity) {
         CloudBridge.this.link.event("activity", activity.ts(), activity.toJson());
      }
   }

   // ---------------------------------------------------------------- Screenshots

   /**
    * Why nothing may be captured with the screen open now, or null. Not one of the integration's
    * own screens (it may show the pairing code), not the chat or a screen typed into (it may show
    * a password or a private message being typed).
    */
   static String screenProblem(Minecraft mc) {
      Screen screen = mc.gui.screen();
      if (screen instanceof CloudSettingsScreen || screen instanceof HudEditScreen) {
         return "The World Autofish settings screen is open in the game; no screenshot is taken while it is.";
      }
      if (screen instanceof ChatScreen || screen != null && screen.getFocused() instanceof EditBox) {
         return "The chat or a text box is open in the game; no screenshot is taken while it is. Try again in a moment.";
      }
      return null;
   }

   /** Starts a screenshot. Null when it began, else why it cannot. */
   private String requestScreenshot(String reason, String commandId, long now) {
      Minecraft mc = Minecraft.getInstance();
      if (!this.control.inWorld()) {
         return "Minecraft is not in a world, so there is nothing to capture.";
      }
      if (this.capture != null) {
         return "Another screenshot is being taken right now. Try again in a moment.";
      }
      String screenProblem = screenProblem(mc);
      if (screenProblem != null) {
         return screenProblem;
      }
      this.capture = new Capture(reason, commandId, now);
      this.framesWithoutHud = 0;
      this.hideHudForCapture = true;
      return null;
   }

   /**
    * Takes the picture once a frame without the HUD was drawn: the game's own framebuffer, never
    * the desktop. Pixels are copied on the client thread and the image closed at once; scaling,
    * JPEG and the upload happen on the link's threads.
    */
   private void captureTick(Minecraft mc, boolean world, long now) {
      Capture c = this.capture;
      if (c == null || c.grabbed) {
         return;
      }
      c.ticks++;
      String screenProblem = world ? screenProblem(mc) : null;
      if (!world || screenProblem != null) {
         this.captureEnded(c, false, null, !world ? "Minecraft left the world before the screenshot was taken." : screenProblem);
         return;
      }
      boolean hudDrawn = this.hud.visible && !mc.gui.hud.isHidden();
      if (c.ticks < 2 || hudDrawn && this.framesWithoutHud < 1 && c.ticks < 10) {
         return;
      }
      c.grabbed = true;
      try {
         Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> this.captured(c, image));
      } catch (Throwable t) {
         this.captureEnded(c, false, null, "The game's picture could not be read: " + CloudLog.describe(t));
      }
   }

   private void captured(Capture c, NativeImage image) {
      int width;
      int height;
      int[] rgb;
      try (image) {
         width = image.getWidth();
         height = image.getHeight();
         rgb = image.getPixels();
      } catch (Throwable t) {
         this.hideHudForCapture = false;
         this.clientTasks.add(() -> this.captureEnded(c, false, null, "The game's picture could not be read: " + CloudLog.describe(t)));
         return;
      }
      this.hideHudForCapture = false;
      if (width < 2 || height < 2 || rgb == null || rgb.length != width * height) {
         this.clientTasks.add(() -> this.captureEnded(c, false, null, "The game's picture was empty."));
         return;
      }
      for (int i = 0; i < rgb.length; i++) {
         rgb[i] &= 0xFFFFFF;
      }
      long takenAt = System.currentTimeMillis();
      ProfitTracker.SessionRecord session = this.tracker.session(takenAt);
      JsonObject meta = new JsonObject();
      meta.addProperty("takenAt", takenAt);
      meta.addProperty("reason", c.reason);
      meta.addProperty("commandId", c.commandId);
      meta.addProperty("status", this.game.status());
      meta.addProperty("island", this.game.inWorld() ? this.game.island() : null);
      meta.addProperty("sessionSec", session == null ? 0L : session.durationSec());
      meta.addProperty("money", session == null ? "0" : io.github.worldautofish.cloud.Amounts.plain(session.money()));
      meta.addProperty("tokens", session == null ? "0" : io.github.worldautofish.cloud.Amounts.plain(session.tokens()));
      CompletableFuture<CloudLink.ScreenshotResult> upload = this.link.uploadScreenshot(rgb, width, height, meta);
      upload.whenComplete((result, problem) -> this.clientTasks.add(() -> {
         if (result != null && result.ok()) {
            this.captureEnded(c, true, result.id(), result.message());
         } else {
            this.captureEnded(c, false, null, result != null ? result.message() : "The upload failed.");
         }
      }));
   }

   /** Client thread: the screenshot is done (uploaded, or given up). */
   private void captureEnded(Capture c, boolean ok, String id, String message) {
      if (this.capture == c) {
         this.capture = null;
      }
      this.hideHudForCapture = false;
      long now = System.currentTimeMillis();
      CloudSettings settings = this.link.settings();
      if (ok) {
         this.shots.taken(c.askedAt);
         JsonObject extra = new JsonObject();
         extra.addProperty("screenshotId", id);
         extra.addProperty("reason", c.reason);
         this.activity("screenshot", "info", "manual".equals(c.reason) ? "Screenshot taken on request." : "Automatic screenshot taken.", extra);
      } else {
         this.screenshotProblem = message;
         if ("auto".equals(c.reason)) {
            this.shots.retrySoon(now, settings.screenshotIntervalSec());
         }
         LOGGER.info("A screenshot was not uploaded: {}", message);
      }
      if (c.commandId != null) {
         this.runner.screenshotDone(c.commandId, ok, ok ? id : message);
      }
   }

   // ---------------------------------------------------------------- The HUD's file

   /** Writes the HUD's config on the link's disk thread. */
   void saveHud() {
      JsonObject copy = this.hud.toJson();
      Path file = this.hudFile;
      try {
         this.link.diskExecutor().execute(() -> {
            try {
               HudConfig.save(file, copy);
            } catch (Exception e) {
               LOGGER.warn("Could not save the HUD's settings: {}", CloudLog.describe(e));
            }
         });
      } catch (RuntimeException e) {
         // The game is closing.
      }
   }

   /** The device name sent when pairing: the player's name, never anything secret. */
   static String deviceName(Minecraft mc) {
      String name = mc.getUser() == null ? null : mc.getUser().getName();
      return name == null || name.isBlank() ? "Minecraft" : name + "'s Minecraft";
   }

   // ---------------------------------------------------------------- The commands' way into the game

   private final class Host implements CommandRunner.Host {
      @Override
      public long now() {
         return System.currentTimeMillis();
      }

      @Override
      public boolean inWorld() {
         return CloudBridge.this.control.inWorld();
      }

      @Override
      public String phase() {
         return CloudBridge.this.control.phase();
      }

      @Override
      public boolean retrying() {
         return CloudBridge.this.control.retrying();
      }

      @Override
      public boolean paused() {
         return CloudBridge.this.paused;
      }

      @Override
      public boolean selling() {
         return CloudBridge.this.control.selling();
      }

      @Override
      public int fishCount() {
         return CloudBridge.this.control.fishCount();
      }

      @Override
      public String detail() {
         return CloudBridge.this.control.doing();
      }

      @Override
      public String lastMessage() {
         return CloudBridge.this.lastMessage;
      }

      @Override
      public long salesFinished() {
         return CloudBridge.this.salesFinished;
      }

      @Override
      public int lastSaleCount() {
         return CloudBridge.this.lastSaleCount;
      }

      @Override
      public void start() {
         CloudBridge.this.control.start();
      }

      @Override
      public void cancelQueued() {
         CloudBridge.this.control.cancelQueued();
      }

      @Override
      public void stop(String endReason) {
         CloudBridge bridge = CloudBridge.this;
         boolean wasPaused = bridge.paused;
         bridge.paused = false;
         bridge.endReason = endReason;
         bridge.stopKind = "dashboard";
         try {
            if (CloudState.enabled(bridge.control.phase(), bridge.control.retrying(), false)) {
               bridge.control.stopAll("Autofishing off (from the dashboard).");
            } else if (wasPaused) {
               bridge.error = null;
               bridge.activity("fishing_stopped", "info", "Autofishing stopped from the dashboard.", null);
            }
         } finally {
            bridge.stopKind = null;
         }
      }

      @Override
      public void pause() {
         CloudBridge bridge = CloudBridge.this;
         long now = System.currentTimeMillis();
         bridge.paused = true;
         bridge.tracker.setPaused(now, true);
         bridge.stopKind = "pause";
         try {
            bridge.control.stopAll("Paused from the dashboard. Resume continues the session.");
         } finally {
            bridge.stopKind = null;
         }
      }

      @Override
      public void restart() {
         CloudBridge bridge = CloudBridge.this;
         if (bridge.paused) {
            bridge.paused = false;
            bridge.tracker.setPaused(System.currentTimeMillis(), false);
         }
         bridge.stopKind = "restart";
         try {
            bridge.control.restart();
         } finally {
            bridge.stopKind = null;
         }
      }

      @Override
      public void sell() {
         CloudBridge.this.control.sell();
      }

      @Override
      public String returnToSpot() {
         return CloudBridge.this.control.returnToSpot();
      }

      @Override
      public String screenshot(String commandId) {
         return CloudBridge.this.requestScreenshot("manual", commandId, System.currentTimeMillis());
      }

      @Override
      public String resetSession() {
         CloudBridge bridge = CloudBridge.this;
         long now = System.currentTimeMillis();
         if (!bridge.tracker.sessionOpen()) {
            return "No session is open, so there was nothing to reset. The lifetime totals stay.";
         }
         boolean wasPaused = bridge.tracker.paused();
         bridge.tracker.endSession(now, "Session statistics reset from the dashboard");
         bridge.tracker.startSession(now);
         if (wasPaused) {
            bridge.tracker.setPaused(now, true);
         }
         return "Session statistics reset: a new session started. The lifetime totals stay.";
      }

      @Override
      public String setAutoScreenshots(boolean enabled, Integer intervalSec) {
         JsonObject change = new JsonObject();
         change.addProperty("autoScreenshots", enabled);
         if (intervalSec != null) {
            change.addProperty("screenshotIntervalSec", intervalSec);
         }
         CloudBridge.this.link.applySettings(change);
         CloudSettings now = CloudBridge.this.link.settings();
         return enabled ? "Automatic screenshots are on, every " + describeInterval(now.screenshotIntervalSec()) + "." : "Automatic screenshots are off.";
      }

      @Override
      public void sendChat(String text) {
         Minecraft mc = Minecraft.getInstance();
         if (mc.player != null) {
            mc.player.connection.sendChat(text);
         }
      }

      @Override
      public void sendCommand(String text) {
         Minecraft mc = Minecraft.getInstance();
         if (mc.player != null) {
            mc.player.connection.sendCommand(text);
         }
      }
   }

   static String describeInterval(int seconds) {
      if (seconds % 3600 == 0) {
         return seconds / 3600 + (seconds == 3600 ? " hour" : " hours");
      }
      if (seconds % 60 == 0) {
         return seconds / 60 + (seconds == 60 ? " minute" : " minutes");
      }
      return seconds + " seconds";
   }

   // ---------------------------------------------------------------- For the screens

   /** The last screenshot problem, for the settings screen; null when the last one worked. */
   String screenshotProblem() {
      return this.screenshotProblem;
   }
}
