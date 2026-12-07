package io.github.worldautofish;

import com.mojang.blaze3d.platform.InputConstants.Type;
import io.github.worldautofish.mixin.FishingHookAccessor;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.Pattern;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.NativeImage;
import java.net.URI;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.client.KeyMapping.Category;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AutoFishClient implements ClientModInitializer {
   private static final Logger LOGGER = LoggerFactory.getLogger("World Autofish");
   private static final AutoFishClient SESSION = new AutoFishClient();
   /** Go and sell once this many inventory slots or fewer are free. */
   private static final int SELL_AT_FREE_SLOTS = 8;
   /** Pause after reeling in before casting again, in ticks (20 ticks = 1 s). */
   private static final int RECAST_MIN_TICKS = 6;
   private static final int RECAST_MAX_TICKS = 10;
   /** How long a reeled-in bobber may stay out before the mod gives up, after that pause. */
   private static final int REEL_TIMEOUT_TICKS = 32;
   /** Pause before recasting while a Feeding Frenzy is on, in ticks. */
   /** Ticks to stand still after arriving on an island before looking around (servers often move you again). */
   private static final int ARRIVAL_SETTLE_TICKS = 50;
   /** Times /fishing is sent for one island arrival. */
   private static final int MAX_FISHING_COMMANDS = 2;
   /** Ticks to wait for the teleport after /fishing. */
   private static final int FISHING_COMMAND_WAIT = 200;
   /** Within this many blocks of the world spawn point counts as "sent to spawn". */
   private static final double SPAWN_RADIUS = 12.0;
   /** After landing, how long to wait for Captain Pinkfin to show up before deciding he is not here. */
   private static final int PINKFIN_WAIT_TICKS = 60;
   /** After a first /fishing, rounds of /spawn then /fishing to get to the fishing island before giving up. */
   private static final int MAX_RECOVERIES = 3;
   /** While fishing, how long Captain Pinkfin may be out of sight before checking where we are (ticks). */
   private static final int PINKFIN_MISSING_TICKS = 20 * 20;
   /** Standing spots the shore search looks at per tick (spread out to avoid lag). */
   private static final int SHORE_SEARCH_BUDGET = 900;
   /** Casts at a crate when the server shows no chain counter. */
   /** A sailing message about the void island counts for an arrival this long after it (ns). */
   private static final long VOID_MESSAGE_NANOS = TimeUnit.SECONDS.toNanos(180L);
   /** Ticks allowed to walk off the edge and reach the water. */
   private static final int WATER_ENTRY_TICKS = 20 * 15;
   private static final Pattern VOID_WORD = Pattern.compile("(?<![a-z])void(?![a-z])");
   /** A void island message this soon after arriving still tells where we arrived (ns). */
   private static final long LATE_VOID_NANOS = TimeUnit.SECONDS.toNanos(60L);
   /** A move this soon after our own /fishing was caused by it (ns). */
   private static final long OWN_COMMAND_NANOS = TimeUnit.SECONDS.toNanos(20L);
   /** A second world change this soon after arriving is part of the same arrival (ns). */
   private static final long SAME_TRIP_NANOS = TimeUnit.SECONDS.toNanos(30L);
   /** Most time a route search may take in one tick; a longer one carries on next tick (ns). */
   private static final long LEG_SEARCH_NANOS = TimeUnit.MILLISECONDS.toNanos(4L);
   /** The chain counter has to be missing this long (ticks) before the crate counts as over. */
   private static final int CRATE_COUNTER_GONE_TICKS = 10;
   /** "No crate yet": far in the past, but not so far that subtracting it from the game time overflows. */
   private static final long NO_CRATE = -1_000_000_000L;
   private static final int CRATE_CASTS = 6;
   private static final int CRATE_MAX_CASTS = 12;
   /** A crate event is given up after this long (ticks). */
   private static final int CRATE_MAX_TICKS = 20 * 50;
   private static final int FRENZY_RECAST_MIN_TICKS = 2;
   private static final int FRENZY_RECAST_MAX_TICKS = 3;
   /**
    * During a frenzy the bobber only has to touch the water: reel in one tick (0.05 s) after it
    * first does, even if no bite was signalled.
    */
   private static final int FRENZY_REEL_AFTER_TICKS = 2;
   /** A frenzy is treated as over after this long without a catch. */
   private static final int FRENZY_NO_CATCH_TICKS = 100;
   /**
    * A frenzy lasts 5 seconds (100 ticks) from the sneak + left-click. Fast fishing starts 8 ticks
    * after that click (once sneak is released), so it runs for the remaining 92 ticks.
    */
   private static final int FRENZY_MAX_TICKS = 100 - 8;
   /**
    * Temporary multipliers: one is put in each time fishing starts, then every 30 minutes the mod
    * uses more until the server says the maximum is reached, so one is always running.
    */
   private static final long MULTIPLIER_CHECK_MS = TimeUnit.MINUTES.toMillis(30);
   private static final Pattern X3_MULTIPLIER = Pattern.compile("temporarymultiplier\\(?[x*]3(?:\\.0+)?\\)?");
   /** Walk until within this many blocks (sideways) of Captain Pinkfin. */
   private static final double VENDOR_APPROACH_RADIUS = 2.0;
   /** Path searches allowed for one walk; long walks are done in several legs. */
   private static final int MAX_PATH_LEGS = 14;
   /** Times the mod reopens the vendor when fish are left over after a sale. */
   private static final int MAX_SALE_ROUNDS = 4;
   /** Fish moves that may fail in a row before selling stops. */
   private static final int MAX_DEPOSIT_FAILURES = 6;
   /** Ticks to wait for one of the vendor's menus to open (20 ticks = 1 s). */
   private static final int MENU_WAIT_TICKS = 100;
   /** No menu this long (ticks) after clicking Captain Pinkfin: click him again (the server sometimes ignores a click). */
   private static final int RECLICK_TICKS = 5;
   /** Clicks on Captain Pinkfin before it gives up (about 5 seconds of quick clicking). */
   private static final int MAX_OPEN_CLICKS = 16;
   /** Times the selling menu may close by itself and be opened again on one trip. */
   private static final int MAX_MENU_REOPENS = 3;
   private KeyMapping toggle;
   private KeyMapping sellKey;
   private KeyMapping mineToggle;
   private ClientPacketListener connection;
   private ClientLevel lastLevel;
   private Vec3 lastPosition;
   private long serverTransferDeadline;
   private LocalPlayer player;
   private final FishingMathGame mathGame = new FishingMathGame();
   private AutoFishClient.Phase phase = AutoFishClient.Phase.OFF;
   /** Tries after a stop that was not the player's doing, and the waits before them (the last one repeats). */
   private static final int MAX_RETRIES = 12;
   private static final int[] RETRY_WAIT_SECONDS = new int[]{20, 40, 60, 300};
   /** Autofishing was switched on by the player and not switched off since. */
   private boolean session;
   /** When (on the mod's clock) to start again by itself after such a stop; 0 for never. */
   private long retryAt;
   private int retries;
   private long retriedAt;
   /** How long a walking phase has been held up by an open screen, and by which one. */
   private int screenWaitTicks;
   private Object screenWaitedOn;
   private boolean walk;
   private boolean jump;
   private boolean sprint;
   private Vec2 walkingInput = Vec2.ZERO;
   private List<Vec3> walkingPath = List.of();
   private Vec3 walkingGoal;
   private int walkingStep;
   private int replans;
   private int delay;
   private int dryTicks;
   private FishingHook reeledBobber;
   private int reelWaitTicks;
   // Feeding Frenzy.
   private boolean frenzyReady;
   private int frenzyStep = -1;
   private boolean frenzyActive;
   private int frenzyTicks;
   private int frenzyLastCatch;
   private int frenzyItems;
   private int hookWaterTicks;
   private boolean sneak;
   // Temporary multipliers.
   private long nextMultiplierAt;
   private int multiplierState;
   private int multiplierWait;
   private int multiplierCountBefore;
   private int multiplierFailures;
   private int multiplierRodSlot;
   private boolean multiplierMaxed;
   private boolean multiplierApplied;
   private long multiplierFirstApplied;
   private int multipliersUsed;
   /** Moves into the hotbar tried this round (the server can refuse them). */
   private int multiplierSwaps;
   private boolean backAtSpot;
   // Island arrival: checking where the server put us, and /fishing.
   private ShoreSpotFinder.Search shoreSearch;
   private boolean arrivalChecked;
   /** Ticks spent standing in water while looking for a fishing spot on an island taken for an ordinary one. */
   private int shoreWaterTicks;
   /** The one /fishing for "at spawn with Captain Pinkfin in sight" was sent for this arrival. */
   private boolean spawnCommandTried;
   /** The void flag came from what the island looks like (water under a cover, standing in water), not from a server message. */
   private boolean voidByTerrain;
   /** The name read off the island's sign, and the world it was read in. */
   private String islandName;
   private ClientLevel islandLevel;
   /** How the island's water lay when it was last looked at. */
   private ShoreSpotFinder.Water waterHere;
   /** No shore spot was found and walking into the water is being tried instead, on a guess (once per search). */
   private boolean waterGuessed;
   /** Counts up to the next look at the island's sign while fishing in the water. */
   private int signCheckTicks;
   /** Times the walk to the shore ended in the water (since the last spot reached). */
   private int shoreSlips;
   /** Times on this island that Captain Pinkfin went out of sight at the fishing spot and a check was started. */
   private int pinkfinAlarms;
   private int fishingCommands;
   private long lastFishingCommandAt = System.nanoTime() - TimeUnit.HOURS.toNanos(1L);
   private int commandWait;
   private Vec3 commandFrom;
   /** 1 after our /spawn (next: /fishing), 2 after the /fishing that follows it; 0 otherwise. */
   private int recoveryStep;
   private int pinkfinWaitTicks;
   private int pinkfinMissingTicks;
   /** Fresh routes onto the planned shore spot when the player ended up beside it. */
   private int shoreApproaches;
   /** Our own /fishing just moved us: it took us where it takes us, so it is not sent again. */
   private boolean commandTeleported;
   /** A route search that is spread over several ticks. */
   private WalkPath.NearSearch legSearch;
   /** Client ticks with a world, for timing that must not jump when the island (and its clock) changes. */
   private long clock;
   // Chained crate event.
   private final Crate.Watcher crateWatcher = new Crate.Watcher();
   private int crateCounterMissing;
   /** A floating chain counter found by the last scan of the entities around, and when that was. */
   private Entity chainLabel;
   private long chainLabelScanAt;
   private long crateSignalAt = NO_CRATE;
   private long crateIgnoreUntil;
   private String crateChat = "";
   private int crateState;
   private int crateWait;
   private int crateFindTries;
   private int crateCasts;
   private int crateHooked;
   private boolean crateChainsSeen;
   private int[] crateFirstChains;
   private boolean crateReported;
   private Crate.Target crateTarget;
   /** The block of the crate the last cast was aimed at, and the ones aimed at before that the bobber missed. */
   private BlockPos crateShotBlock;
   private final java.util.Set<BlockPos> crateMissed = new java.util.HashSet<>();
   private Crate.Aim crateAim;
   private Vec3 crateBias = Vec3.ZERO;
   private float crateReturnYaw;
   private float crateReturnPitch;
   private Vec3 lastBobberPosition;
   /** This crate event was dealt with (or given up on): wait until its counter has gone. */
   private boolean crateHandled;
   private int crateCounterGoneTicks;
   // Void island: walk off the edge into the water below and fish from inside the water.
   private boolean voidIsland;
   private ClientLevel voidLevel;
   private boolean voidMessageSinceArrival;
   private long lastVoidMessageAt = System.nanoTime() - TimeUnit.HOURS.toNanos(1L);
   /** When the current level was entered (System.nanoTime). */
   private long levelEnteredAt = System.nanoTime() - TimeUnit.HOURS.toNanos(1L);
   private boolean waterFishing;
   private boolean enteringWater;
   private int waterEntryTicks;
   private int fallTicks;
   private double entryEdgeY;
   private int outOfWaterTicks;
   private int leaveAttempts;
   private Vec3 leaveFrom;
   /** /fishing was sent to get out of the water for a sale, and the walk to the vendor has not started. */
   private boolean leavingWater;
   /** That /fishing moved us to another world, which counts as having left the water. */
   private boolean leaveMoved;
   /** This selling trip started in the water: afterwards, walk back into it. */
   private boolean sellFromWater;
   /** RETURN is heading for the edge where we walked into the water, to go in again there. */
   private boolean returnIntoWater;
   /** Where we last walked off into the water on this level, facing the way we went in. */
   private ShoreSpotFinder.Spot waterEntrySpot;
   private ClientLevel waterEntryLevel;
   private int waterEntryFailures;
   private FishingHook splashedBobber;
   private long splashTick;
   private final PathSteering.Progress walkingProgress = new PathSteering.Progress();
   private final Human human = new Human();
   private final Human.LookSink look = new Human.LookSink() {
      @Override
      public float yaw() {
         return AutoFishClient.this.player.getYRot();
      }

      @Override
      public float pitch() {
         return AutoFishClient.this.player.getXRot();
      }

      @Override
      public void set(float yaw, float pitch) {
         AutoFishClient.this.player.setYRot(yaw);
         AutoFishClient.this.player.setXRot(Mth.clamp(pitch, -90.0F, 90.0F));
      }
   };
   private ShoreSpotFinder.Spot islandFishingSpot;
   private int shoreSearchTicks;
   /** The F7 coal miner and the adapters it acts through. */
   private final CoalMiner miner = new CoalMiner();
   private final GameMine gameMine = new GameMine();
   // Selling trip.
   private Entity vendor;
   private boolean resumeFishing;
   private Vec3 fishingSpot;
   private float fishingYaw;
   private float fishingPitch;
   private int pathLegs;
   private int fishBeforeTrip;
   private int fishBeforeSale;
   private int saleRounds;
   private int menuWait;
   private int openAttempts;
   private int menuReopens;
   private boolean settling;
   private Screen vendorRootScreen;
   private String vendorRootPage;
   private int depositSource = -1;
   private int depositTarget = -1;
   private ItemStack depositStack = ItemStack.EMPTY;
   private int depositInventoryBefore;
   private boolean depositPlaced;
   private boolean quickMoveFailed;
   private int depositFailures;
   private int depositMoves;
   /** Empty slots that refused the stack being put in: two, and the stack is skipped. */
   private int depositRefusals;
   /** A fish was put into a menu slot by hand in this round, so empty slots are known to take fish. */
   private boolean depositPlacedAny;
   /** Ticks the selling menu has been closed while it should be open. */
   private int menuClosedTicks;
   private int confirmClicks;
   private final Set<Integer> refusedSlots = new HashSet<>();
   private final Set<Integer> skippedFish = new HashSet<>();

   // ---------------------------------------------------------------- Control page state

   /** Ticks of the game, in a world or not. */
   private long panelClock;
   /** Start, stop, sell and mining toggle asked for on the control page; handled like key presses. */
   private boolean panelStart;
   private boolean panelStop;
   /** Sell and mining asked for on the page: 0 nothing, 1 start, 2 stop. Said outright, so a second tap cannot undo the first. */
   private int panelSell;
   private int panelMine;
   /** The server last played on, for the Reconnect button. */
   private ServerData lastServer;
   /** Ticks until the reconnect, or -1. */
   private int reconnectIn = -1;
   private boolean panelAnnounced;
   private String lastMessage = "";
   private long lastMessageAt;
   private long runningSince;
   private long screenShotAt;
   private boolean screenShotPending;

   public void onInitializeClient() {
      Category category = Category.register(Identifier.fromNamespaceAndPath("world_autofish", "controls"));
      SESSION.toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.world_autofish.toggle", Type.KEYSYM, 297, category));
      SESSION.sellKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.world_autofish.setup", Type.KEYSYM, 298, category));
      SESSION.mineToggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.world_autofish.mine", Type.KEYSYM, 296, category));
      // World Autofish Cloud: the online integration runs after the routine in every tick.
      ClientTickEvents.END_CLIENT_TICK.register(mc -> {
         SESSION.tick(mc);
         CloudBridge.tick(mc);
         SESSION.sendAutoReply(mc);
         SESSION.checkSchedule(mc);
         PowerSaver.tick(mc, SESSION.autoReplyActive(), text -> message(mc, text));
      });
      ControlPanel.start(FabricLoader.getInstance().getConfigDir());
      CloudBridge.init(FabricLoader.getInstance().getConfigDir(), SESSION.new CloudAccess(), category);
      ClientLifecycleEvents.CLIENT_STOPPING.register(CloudBridge::shutdown);
      ClientLifecycleEvents.CLIENT_STOPPING.register(PowerSaver::shutdown);
      AutoReply.load(FabricLoader.getInstance().getConfigDir());
      RunSchedule.load(FabricLoader.getInstance().getConfigDir());
      PowerSaver.load(FabricLoader.getInstance().getConfigDir());
      ClientReceiveMessageEvents.CHAT.register((text, signed, sender, type, time) -> {
         ControlPanel.log("chat", text.getString());
         CloudBridge.onPlayerChat(text, sender == null ? null : sender.name());
         boolean whisper = type != null && (type.chatType().is(ChatType.MSG_COMMAND_INCOMING) || type.chatType().is(ChatType.TEAM_MSG_COMMAND_INCOMING));
         SESSION.autoReplyTo(text.getString(), sender == null ? null : sender.name(), whisper);
      });
      ClientReceiveMessageEvents.GAME.register((text, overlay) -> {
         if (overlay) {
            // An action bar text sent as a chat overlay: the crate's chain counter may be in it.
            BossBars.actionBar(text);
         } else {
            ControlPanel.log("chat", text.getString());
            CloudBridge.onServerMessage(text);
            SESSION.autoReplyTo(text.getString(), null, false);
         }
         SESSION.onGameMessage(text);
      });
   }

   private static boolean hasWorld(Minecraft var0) {
      return var0.player != null && var0.level != null && var0.gameMode != null;
   }

   public static boolean hasActiveSession(Minecraft var0) {
      return SESSION.phase != AutoFishClient.Phase.OFF && hasWorld(var0) && var0.player == SESSION.player && var0.player.connection == SESSION.connection;
   }

   /** Running, or about to start again by itself: the game must not sit in its pause menu meanwhile. */
   public static boolean staysAwake(Minecraft mc) {
      return hasActiveSession(mc) || SESSION.retryAt != 0L && hasWorld(mc);
   }

   public static void beforeServerTransfer() {
      CloudBridge.onServerTransfer();
      Minecraft mc = Minecraft.getInstance();
      // Also while waiting to start again by itself: the new island is where that happens.
      boolean waiting = SESSION.retryAt != 0L && hasWorld(mc);
      if (hasActiveSession(mc) && SESSION.phase != AutoFishClient.Phase.MINE_COAL || waiting) {
         SESSION.serverTransferDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60L);
      }
   }

   public static void afterServerPosition(ClientPacketListener listener) {
      Minecraft mc = Minecraft.getInstance();
      if (!hasActiveSession(mc) || SESSION.connection != listener || SESSION.lastLevel != mc.level
         || SESSION.lastPosition == null || !mc.player.isAlive()) {
         return;
      }

      Vec3 position = mc.player.position();
      boolean mining = SESSION.phase == AutoFishClient.Phase.MINE_COAL;
      if (mining && position.y - SESSION.lastPosition.y >= 2.0) {
         // The mine was reset: forget the target, route and skipped blocks, settle, then look again.
         SESSION.miner.teleportedUp(SESSION.gameMine);
         SESSION.resetWalkingPath();
         SESSION.walk = false;
         SESSION.jump = false;
      } else if (position.distanceToSqr(SESSION.lastPosition) >= 16.0) {
         if (mining) {
            SESSION.stop(mc, "Mining stopped after the server moved you.");
         } else if (SESSION.phase != AutoFishClient.Phase.LEAVE_WATER) {
            // Put somewhere by the server (/fishing, or back to spawn): this is where players arrive.
            SESSION.noteLanding(mc);
            SESSION.beginShoreSearch(mc, false);
         }
      } else {
         return;
      }
      SESSION.lastPosition = position;
   }

   private void tick(Minecraft mc) {
      this.walk = false;
      this.jump = false;
      this.sprint = false;
      try {
         this.panelTick(mc);
      } catch (RuntimeException e) {
         ControlPanel.log("panel", "Control page problem: " + e);
      }
      if (!hasWorld(mc)) {
         this.resetCoalMining(mc);
         if (mc.gui.screen() instanceof DisconnectedScreen || mc.gui.screen() instanceof TitleScreen) {
            this.serverTransferDeadline = 0L;
         }

         this.mathGame.reset();
         this.connection = null;
         this.lastLevel = null;
         this.lastPosition = null;
         this.islandFishingSpot = null;
         this.player = null;
         this.vendor = null;
         this.vendorRootScreen = null;
         this.reeledBobber = null;
         this.splashedBobber = null;
         // Let go of the old world (it is only looked up by identity), and of what the session was doing there.
         this.voidLevel = null;
         this.shoreSearch = null;
         this.legSearch = null;
         this.crateTarget = null;
         this.chainLabel = null;
         this.waterEntrySpot = null;
         this.waterEntryLevel = null;
         this.crateWatcher.reset();
         CrateBlocks.reset();
         this.clearModeState();
         this.phase = AutoFishClient.Phase.OFF;
         if (this.serverTransferDeadline == 0L || System.nanoTime() - this.serverTransferDeadline >= 0L) {
            // Not on the way to another island (left the server, or the move took too long): the
            // session is over. A move under way carries on in the new world.
            this.session = false;
            this.retryAt = 0L;
            this.retries = 0;
         }
         this.toggle.consumeClick();
         this.sellKey.consumeClick();
         this.mineToggle.consumeClick();
         this.clearPanelPresses("You are not in a world.");
         return;
      }

      this.clock++;
      boolean islandChanged = false;
      if (mc.player.connection != this.connection) {
         this.resetCoalMining(mc);
         islandChanged = this.serverTransferDeadline != 0L && System.nanoTime() - this.serverTransferDeadline < 0L;
         this.serverTransferDeadline = 0L;
         this.mathGame.reset();
         this.connection = mc.player.connection;
         this.phase = AutoFishClient.Phase.OFF;
         this.vendor = null;
         this.vendorRootScreen = null;
         // Arrived by a server move: the shore search below carries the session on. Joined anew: it is over.
         this.retryAt = 0L;
         if (!islandChanged) {
            this.session = false;
            this.retries = 0;
         }
      }

      boolean refreshed = false;
      Vec3 before = null;
      if (mc.player != this.player || mc.level != this.lastLevel) {
         boolean running = this.phase != AutoFishClient.Phase.OFF && this.phase != AutoFishClient.Phase.MINE_COAL && this.player != null;
         // Respawned in the same world without dying (say, a plugin refreshing the player): carry on here.
         refreshed = running && mc.level == this.lastLevel && !this.player.isDeadOrDying();
         islandChanged |= running && !refreshed && this.player.isAlive();
         before = this.player != null ? this.player.position() : null;
         if (running && !refreshed && !this.player.isAlive() && this.session) {
            // Died and came back somewhere else: nothing carries on from there, so start over after the usual wait.
            if (this.retries < MAX_RETRIES) {
               int wait = RETRY_WAIT_SECONDS[Math.min(this.retries, RETRY_WAIT_SECONDS.length - 1)];
               this.retryAt = this.clock + wait * 20L;
               message(mc, "You died, so autofishing was interrupted. Starting again by itself in "
                  + (wait >= 120 ? wait / 60 + " min" : wait + " s") + " (F8 switches it off).");
            } else {
               this.session = false;
               this.retryAt = 0L;
               this.retries = 0;
               String text = "You died, so autofishing was interrupted. Gave up after " + MAX_RETRIES + " tries.";
               message(mc, text);
               CloudBridge.onStopped(text, true, false);
            }
         }
         this.resetCoalMining(mc);
         this.phase = AutoFishClient.Phase.OFF;
         this.vendor = null;
         this.player = mc.player;
         this.islandFishingSpot = null;
         if (mc.level != this.lastLevel) {
            this.lastLevel = mc.level;
            this.enteredLevel(mc);
         }
      }

      this.lastPosition = this.player.position();
      if ((islandChanged || refreshed) && this.player.isAlive()) {
         if (this.leavingWater && System.nanoTime() - this.lastFishingCommandAt < OWN_COMMAND_NANOS) {
            // Our /fishing out of the water took us somewhere else: go and sell from there.
            this.phase = AutoFishClient.Phase.LEAVE_WATER;
            this.leaveMoved = true;
            this.commandWait = FISHING_COMMAND_WAIT;
            this.delay = ARRIVAL_SETTLE_TICKS;
         } else if (islandChanged) {
            CloudBridge.onIslandChanged();
            this.noteLanding(mc);
            this.beginShoreSearch(mc, true);
         } else {
            this.beginShoreSearch(mc, false);
            // Not moved anywhere: no need to check for spawn and send /fishing.
            this.arrivalChecked = before != null && before.distanceToSqr(this.player.position()) < 16.0;
         }
      }
      if ((this.phase == AutoFishClient.Phase.FISH || this.phase == AutoFishClient.Phase.CRATE) && this.clock % 10L == 0L) {
         this.crateWatcher.scan(mc.level, this.player, this.clock);
      }

      if (this.toggle.consumeClick()) {
         this.toggle(mc);
      }

      if (this.mineToggle.consumeClick() && mc.gui.screen() == null) {
         this.toggleCoalMining(mc);
      }

      if (this.sellKey.consumeClick() && mc.gui.screen() == null) {
         this.sellNow(mc);
      }
      this.panelPresses(mc);

      if (this.phase == AutoFishClient.Phase.OFF && this.retryAt != 0L && this.clock >= this.retryAt) {
         this.retry(mc);
      }
      if (this.retries > 0 && this.phase == AutoFishClient.Phase.FISH && this.clock - this.retriedAt > 20L * 180L) {
         // Fishing again for a few minutes: whatever went wrong is over.
         this.retries = 0;
      }
      if (this.phase == AutoFishClient.Phase.OFF) {
         this.mathGame.reset();
         return;
      }
      if (!this.player.isAlive() || this.player.isSpectator() || this.player.isPassenger()) {
         this.stop(mc, "Autofishing stopped.");
         return;
      }

      Screen screen = mc.gui.screen();
      AbstractContainerMenu openMenu = screen instanceof AbstractContainerScreen<?> containerScreen ? containerScreen.getMenu() : null;
      if (this.mathGame.shouldNotify(openMenu, this.player.getInventory())) {
         message(mc, "Fishing Math Game is open! Answering it.");
         FishingMathGame.playChime();
      }

      if (mc.isPaused() || mc.gui.overlay() != null) {
         this.stopCoalBreak(mc);
         return;
      }
      if (this.phase == AutoFishClient.Phase.MINE_COAL && screen != null) {
         this.stopCoalBreak(mc);
         return;
      }
      if (this.walksInWorld()) {
         // Another screen (such as the math game or chat) is open: wait for it to close, then carry on.
         if (screen != null || this.player.containerMenu != this.player.inventoryMenu || !this.player.containerMenu.getCarried().isEmpty()) {
            if (this.waitForScreen(mc, screen)) {
               return;
            }
         } else {
            this.screenWaitTicks = 0;
            this.screenWaitedOn = null;
         }
      }
      if (openMenu != null && openMenu != this.player.inventoryMenu && FishingMathGame.looksLikeMathGame(openMenu, this.player.getInventory())) {
         // The Fishing Math Game is open: it gets answered, and the menu steps must not close it or click fish into it.
         return;
      }
      if (this.lateVoidMessage(mc)) {
         this.handleLateVoidMessage(mc);
      }

      switch (this.phase) {
         case FISH -> this.fish(mc);
         case MINE_COAL -> this.mineCoal(mc);
         case FIND_SHORE -> this.findShore(mc);
         case TO_SHORE -> this.walkToShore(mc);
         case TO_VENDOR -> this.walkToVendor(mc);
         case FACE_VENDOR -> this.faceVendor(mc);
         case OPEN_VENDOR -> this.checkVendorMenu(mc);
         case OPEN_FISH_MENU -> this.checkFishMenu(mc);
         case DEPOSIT_FISH -> this.depositFish(mc);
         case COMMIT_DEPOSIT -> this.commitDeposit(mc);
         case WAIT_FOR_SALE -> this.finishSale(mc);
         case RETURN -> this.walkBack(mc);
         case MULTIPLIER -> this.useMultipliers(mc);
         case TRASH -> this.useTrash(mc);
         case CRATE -> this.crate(mc);
         case ENTER_WATER -> this.enterWater(mc);
         case LEAVE_WATER -> this.leaveWater(mc);
         default -> {
         }
      }
   }

   /** Phases that act in the world rather than in a menu, so they pause while a screen is open. */
   private boolean walksInWorld() {
      return switch (this.phase) {
         case FISH, FIND_SHORE, TO_SHORE, TO_VENDOR, FACE_VENDOR, RETURN, CRATE, ENTER_WATER, LEAVE_WATER -> true;
         default -> false;
      };
   }

   private boolean isSelling() {
      return switch (this.phase) {
         case TO_VENDOR, FACE_VENDOR, OPEN_VENDOR, OPEN_FISH_MENU, DEPOSIT_FISH, COMMIT_DEPOSIT, WAIT_FOR_SALE, RETURN, LEAVE_WATER -> true;
         default -> false;
      };
   }

   // ---------------------------------------------------------------- Which island this is

   /** A different level (another island, or the same one loaded again): is it the void island? */
   private void enteredLevel(Minecraft mc) {
      long now = System.nanoTime();
      boolean sailed = this.voidMessageSinceArrival && now - this.lastVoidMessageAt < VOID_MESSAGE_NANOS;
      // Our own /fishing, or a second move right after arriving, does not change which island this is.
      // What was worked out from the look of one island holds only across our own /fishing (a sale
      // from the water); the next island is looked at afresh.
      boolean sameTrip = now - this.lastFishingCommandAt < OWN_COMMAND_NANOS || !this.voidByTerrain && now - this.levelEnteredAt < SAME_TRIP_NANOS;
      if (sailed) {
         this.voidIsland = true;
         this.voidByTerrain = false;
      } else if (!sameTrip) {
         this.voidIsland = false;
         this.voidByTerrain = false;
      }
      this.pinkfinAlarms = 0;
      this.shoreSlips = 0;
      this.islandName = null;
      this.islandLevel = null;
      this.waterHere = null;
      this.voidMessageSinceArrival = false;
      this.voidLevel = mc.level;
      this.levelEnteredAt = now;
      this.waterEntrySpot = null;
      this.waterEntryLevel = null;
      this.waterEntryFailures = 0;
      this.chainLabel = null;
      // A crate here is a new crate, whatever happened with one on the last island.
      this.crateSignalAt = NO_CRATE;
      this.crateIgnoreUntil = 0L;
      this.crateHandled = false;
      this.crateCounterGoneTicks = 0;
   }

   /** On the void island, where the fishing is done from inside the water. */
   private boolean onVoidIsland(Minecraft mc) {
      return this.voidIsland && mc.level != null && mc.level == this.voidLevel;
   }

   /** A void island message that came just after arriving here, while this island was taken for an ordinary one. */
   private boolean lateVoidMessage(Minecraft mc) {
      if (this.islandNameHere(mc) != null) {
         // This island's sign was read and names another island: the message is about the next trip.
         return false;
      }
      return this.voidMessageSinceArrival && !this.onVoidIsland(mc) && this.lastVoidMessageAt - this.levelEnteredAt < LATE_VOID_NANOS;
   }

   /** The island's water is fished from inside, as told by what the mod sees here and not by a server message. */
   private void promoteByTerrain(Minecraft mc) {
      this.promoteVoidIsland(mc);
      this.voidByTerrain = true;
   }

   /**
    * Works out what kind of island this is from what is in sight: its sign (the island's name) and
    * how its water lies. On the void island the water is under the void and the fishing is done
    * from inside it; on every other island the fishing is done from the shore.
    *
    * <p>The void island: its water lies under portal blocks, or its sign names it. Another
    * island: its sign gives another name (and its water is not mostly covered). With neither in
    * sight, what was known before stands (a message about sailing to the void island, or an
    * earlier look).
    *
    * @return true when the island turned out to be of the other kind than it was taken for
    */
   private boolean identifyIsland(Minecraft mc, boolean announce) {
      ShoreSpotFinder.Water water = ShoreSpotFinder.water(mc.level, this.player);
      String name = IslandSign.name(mc.level, this.player);
      boolean was = this.onVoidIsland(mc);
      this.islandName = name;
      this.islandLevel = mc.level;
      this.waterHere = water;
      boolean nowVoid = was;
      String how = null;
      if (water.underVoid()) {
         nowVoid = true;
         how = "the water here is under the void";
      } else if (IslandSign.saysVoid(name)) {
         nowVoid = true;
         how = "the island's sign says so";
      } else if (name != null && !water.mostlyCovered() && (!this.player.isInWater() || water.clearlyOpen())) {
         // The sign names another island. (From down in the water the surface may be out of
         // view: then only open water all around settles it.)
         nowVoid = false;
      }
      if (nowVoid && !was) {
         this.promoteByTerrain(mc);
      } else if (!nowVoid && was) {
         this.voidIsland = false;
         this.voidByTerrain = false;
      }
      if (nowVoid && (announce || !was)) {
         message(mc, (name != null ? name : "Void island") + ": fishing from inside the water" + (how != null ? " (" + how + ")." : "."));
      } else if (!nowVoid && name != null && (announce || was)) {
         message(mc, name + ": fishing from the shore.");
      }
      return nowVoid != was;
   }

   /** Plenty of open water was seen on this island: it is fished from the shore. */
   private boolean openWaterKnown(Minecraft mc) {
      return this.waterHere != null && mc.level != null && mc.level == this.islandLevel && this.waterHere.clearlyOpen();
   }

   /**
    * Fishing in the water, yet the island's sign names an island other than the void island and
    * there is open water all around: an ordinary island, fished from the shore. Get out.
    */
   private boolean leaveOrdinaryWater(Minecraft mc) {
      String name = IslandSign.name(mc.level, this.player);
      if (name == null || IslandSign.saysVoid(name) || !this.player.isInWater()) {
         return false;
      }
      ShoreSpotFinder.Water water = ShoreSpotFinder.water(mc.level, this.player);
      if (!water.clearlyOpen()) {
         return false;
      }
      this.islandName = name;
      this.islandLevel = mc.level;
      this.waterHere = water;
      this.voidIsland = false;
      this.voidByTerrain = false;
      InteractionHand hand = this.rodHand();
      if (this.player.fishing != null && hand != null) {
         this.useRod(mc, hand);
      }
      this.beginShoreSearch(mc, false);
      this.arrivalChecked = true;
      this.commandTeleported = false;
      this.delay = Human.reaction(10, 20);
      message(mc, name + " is fished from the shore, not from inside the water. Getting out.");
      return true;
   }

   /** The name on this island's sign, as last read; null when no sign was in sight. */
   private String islandNameHere(Minecraft mc) {
      return mc.level != null && mc.level == this.islandLevel ? this.islandName : null;
   }

   private void promoteVoidIsland(Minecraft mc) {
      this.voidByTerrain = false;
      this.voidIsland = true;
      this.voidLevel = mc.level;
      this.voidMessageSinceArrival = false;
   }

   /** The void island message came after arriving: from the shore, switch to fishing in the water. */
   private void handleLateVoidMessage(Minecraft mc) {
      boolean fromShore = this.phase == AutoFishClient.Phase.FIND_SHORE || this.phase == AutoFishClient.Phase.TO_SHORE
         || this.phase == AutoFishClient.Phase.FISH && !this.waterFishing && this.frenzyStep < 0 && !this.frenzyActive;
      if (!fromShore) {
         // Busy (selling, a crate, multipliers): handled once back to fishing.
         return;
      }
      this.promoteVoidIsland(mc);
      InteractionHand hand = this.rodHand();
      if (this.player.fishing != null && hand != null) {
         this.useRod(mc, hand);
      }
      if (this.phase == AutoFishClient.Phase.FIND_SHORE) {
         // The search under way looks for a shore spot: start one for a way into the water instead.
         this.shoreSearch = null;
      } else {
         this.beginShoreSearch(mc, false);
         this.arrivalChecked = true;
         this.delay = Human.reaction(10, 20);
      }
      message(mc, "Void island: walking into the water to fish.");
   }

   /** Forgets what an earlier session was in the middle of: water fishing, a frenzy, a multiplier round. */
   private void clearModeState() {
      this.waterFishing = false;
      this.enteringWater = false;
      this.returnIntoWater = false;
      this.frenzyReady = false;
      this.frenzyStep = -1;
      this.frenzyActive = false;
      this.sneak = false;
      this.multiplierState = 0;
   }

   private void toggle(Minecraft mc) {
      CloudBridge.stopAskedInGame();
      if (this.phase == AutoFishClient.Phase.MINE_COAL) {
         this.stopForGood(mc, "Coal mining off.");
      } else if (this.phase != AutoFishClient.Phase.OFF) {
         this.stopForGood(mc, "Autofishing off.");
      } else if (this.retryAt != 0L) {
         // Waiting to start again by itself: to the player that is still "on".
         this.stopForGood(mc, "Autofishing off.");
      } else if (this.breakUntil != 0L) {
         this.stopForGood(mc, "Break cancelled: autofishing stays off. Press F8 to fish now.");
      } else if (this.rodHand() == null) {
         message(mc, "Hold a fishing rod first.");
      } else {
         this.retries = 0;
         this.startFishing(mc);
      }
   }

   /**
    * Starts over by itself after a stop that was not the player's doing: closes a menu left open,
    * goes back to the island's landing with /fishing and walks to the fishing spot from there.
    */
   private void retry(Minecraft mc) {
      Screen screen = mc.gui.screen();
      if (!this.player.isAlive() || this.player.isSpectator() || mc.gui.overlay() != null) {
         this.retryAt = this.clock + 100L;
         return;
      }
      boolean mathGame = this.player.containerMenu != this.player.inventoryMenu
         && FishingMathGame.looksLikeMathGame(this.player.containerMenu, this.player.getInventory());
      if (!mathGame && screen instanceof AbstractContainerScreen<?>) {
         this.player.closeContainer();
         this.retryAt = this.clock + 20L;
         return;
      }
      if (screen instanceof PauseScreen) {
         mc.gui.setScreen(null);
         this.retryAt = this.clock + 10L;
         return;
      }
      if (!mathGame && screen != null) {
         // The chat or some other screen of the player's own: wait for it.
         this.retryAt = this.clock + 100L;
         return;
      }
      if (this.rodHand() == null) {
         Inventory inventory = this.player.getInventory();
         for (int slot = 0; slot < 9; slot++) {
            if (inventory.getItem(slot).getItem() instanceof FishingRodItem) {
               inventory.setSelectedSlot(slot);
               this.retryAt = this.clock + 10L;
               return;
            }
         }
         this.stopForGood(mc, "Not starting again: there is no fishing rod in the hotbar. Hold one and press F8.");
         return;
      }
      this.retryAt = 0L;
      this.retries++;
      this.retriedAt = this.clock;
      this.startFishing(mc);
      if (this.phase == AutoFishClient.Phase.FIND_SHORE && !mathGame) {
         this.sendFishingCommandSaying(mc, "Starting again (try " + this.retries + " of " + MAX_RETRIES + "): sent /fishing to start over from the landing.");
      }
   }

   /**
    * A walking phase is held up by an open screen. A menu of the server's that stays open is closed
    * after a while (nobody is there to do it); the vendor's menu coming up late is taken from there.
    * True while the phase has to wait.
    */
   private boolean waitForScreen(Minecraft mc, Screen screen) {
      boolean serverMenu = this.player.containerMenu != this.player.inventoryMenu;
      if (serverMenu && FishingMathGame.looksLikeMathGame(this.player.containerMenu, this.player.getInventory())) {
         this.screenWaitTicks = 0;
         return true;
      }
      Object waitedOn = serverMenu ? this.player.containerMenu : screen;
      if (waitedOn != this.screenWaitedOn) {
         // A different menu or screen than the one counted so far: its wait starts now.
         this.screenWaitedOn = waitedOn;
         this.screenWaitTicks = 0;
      }
      if (serverMenu && this.phase == AutoFishClient.Phase.FACE_VENDOR && screen instanceof AbstractContainerScreen<?> open
         && this.looksLikeVendor(open)) {
         this.screenWaitTicks = 0;
         this.phase = AutoFishClient.Phase.OPEN_VENDOR;
         this.menuWait = MENU_WAIT_TICKS;
         this.vendorRootScreen = null;
         this.settling = false;
         return false;
      }
      this.screenWaitTicks++;
      int limit = this.phase == AutoFishClient.Phase.FISH || this.phase == AutoFishClient.Phase.CRATE ? 600 : 200;
      if (serverMenu && this.screenWaitTicks >= limit) {
         this.screenWaitTicks = 0;
         this.player.closeContainer();
         message(mc, "A menu stayed open while the mod was waiting to move. Closed it to carry on.");
      } else if (!serverMenu && this.screenWaitTicks == 1200) {
         message(mc, "Waiting for a screen to be closed. Autofishing carries on once it is.");
      }
      return true;
   }

   private void startFishing(Minecraft mc) {
      // Whatever an earlier session was doing (say, before a disconnect) is over.
      this.clearModeState();
      this.session = true;
      this.retryAt = 0L;
      // A multiplier goes in as soon as fishing starts (and after every break).
      this.nextMultiplierAt = 0L;
      this.screenWaitTicks = 0;
      this.leavingWater = false;
      this.sellFromWater = false;
      this.recoveryStep = 0;
      this.pinkfinMissingTicks = 0;
      if (this.lateVoidMessage(mc)) {
         this.promoteVoidIsland(mc);
      }
      this.shoreSlips = 0;
      // Which kind of island this is decides where the fishing is done: inside the water on the
      // void island, from the shore on every other one.
      this.identifyIsland(mc, false);
      if (this.onVoidIsland(mc) && this.player.isInWater()) {
         // Started from inside the water on the void island: fish right here.
         this.startWaterFishing(mc, this.player.getYRot(), "Autofishing on, in the water.");
      } else if (this.onVoidIsland(mc)) {
         // On the void island the fishing is done from inside the water.
         this.beginShoreSearch(mc, false);
         this.arrivalChecked = true;
         this.delay = 5;
         message(mc, "Autofishing on. Void island: walking into the water.");
      } else {
         // Never cast from wherever the player happens to stand: check this is the fishing island
         // (not spawn), then walk to the fishing spot. Standing on it already costs a moment only.
         boolean here = Pinkfin.find(mc.level, this.player) != null;
         this.beginShoreSearch(mc, false);
         this.commandTeleported = false;
         this.delay = 5;
         message(mc, !here ? "Autofishing on. " + Pinkfin.NAME + " is not in sight: checking where you are."
            : this.player.isInWater() ? "Autofishing on. This island is fished from the shore: getting out of the water."
            : "Autofishing on. Going to the fishing spot.");
      }
   }

   /** The sell key: go and sell now, or cancel a trip under way. */
   private void sellNow(Minecraft mc) {
      if (this.isSelling()) {
         CloudBridge.stopAskedInGame();
         this.stopForGood(mc, "Selling cancelled.");
      } else if (this.phase == AutoFishClient.Phase.OFF && this.retryAt != 0L) {
         this.stopForGood(mc, "Autofishing off. Press the sell key again to sell.");
      } else if (this.phase != AutoFishClient.Phase.OFF && this.phase != AutoFishClient.Phase.FISH) {
         message(mc, "Wait until the mod is fishing or off, then press the sell key.");
      } else if (this.countFish(false) == 0) {
         message(mc, "No fish to sell.");
      } else {
         boolean resume = this.phase == AutoFishClient.Phase.FISH;
         InteractionHand hand = this.rodHand();
         if (this.player.fishing != null && hand != null) {
            this.useRod(mc, hand);
         }
         this.startSelling(mc, resume);
      }
   }

   private void fish(Minecraft mc) {
      InteractionHand hand = this.rodHand();
      if (hand == null) {
         this.stopForGood(mc, "Autofishing stopped. Hold a fishing rod to resume.");
         return;
      }
      if (this.frenzyStep >= 0) {
         this.stepFrenzyActivation(mc);
         return;
      }
      if (this.frenzyReady) {
         this.frenzyReady = false;
         if (hand == InteractionHand.MAIN_HAND) {
            this.frenzyStep = 0;
            return;
         }
         message(mc, "Feeding Frenzy is ready: hold your rod in your main hand so the mod can use it.");
      }
      this.trackFrenzy(mc);
      if (!this.frenzyActive && mc.gui.screen() == null) {
         this.pinkfinMissingTicks = Pinkfin.find(mc.level, this.player) == null ? this.pinkfinMissingTicks + 1 : 0;
         if (this.pinkfinMissingTicks > PINKFIN_MISSING_TICKS && this.pinkfinAlarms >= 2) {
            // Checked twice on this island and ended up back here: he is just out of sight from this spot.
            this.pinkfinMissingTicks = 0;
         } else if (this.pinkfinMissingTicks > PINKFIN_MISSING_TICKS) {
            this.pinkfinAlarms++;
            this.beginShoreSearch(mc, false);
            message(mc, Pinkfin.NAME + " has not been in sight for 20 seconds. Checking where you are.");
            return;
         }
      }
      if (!this.frenzyActive && this.crateSignalled(mc)) {
         this.startCrate(mc, hand);
         return;
      }
      FishingHook hook = this.player.fishing;
      boolean lowSpace = this.freeSlots() <= SELL_AT_FREE_SLOTS;
      boolean full = this.player.getInventory().getFreeSlot() < 0;
      if (hook != null) {
         if (hook.getHookedIn() != null) {
            if (hook != this.reeledBobber) {
               // Snagged something (perhaps a crate rising out of the water): just reel it in.
               this.reel(mc, hand, hook);
            } else if (++this.reelWaitTicks > REEL_TIMEOUT_TICKS) {
               this.stop(mc, "Autofishing stopped. The hook is stuck on an entity.");
            }
            return;
         }
         this.lastBobberPosition = hook.position();

         boolean inWater = hook.level().getFluidState(hook.blockPosition()).is(FluidTags.WATER);
         this.hookWaterTicks = hook != this.reeledBobber && inWater ? this.hookWaterTicks + 1 : 0;
         boolean biting = ((FishingHookAccessor)hook).worldAutofish$isBiting() || this.hasRecentSplash(hook)
            || this.frenzyActive && this.hookWaterTicks >= FRENZY_REEL_AFTER_TICKS;
         if (hook != this.reeledBobber && biting) {
            this.reel(mc, hand, hook);
            return;
         }
      }

      if (this.islandFishingSpot != null && this.waterFishing) {
         // Fishing from inside the water: drifting about is fine, being out of it is not.
         if (this.player.isInWater()) {
            this.outOfWaterTicks = 0;
            if (++this.signCheckTicks >= 100) {
               this.signCheckTicks = 0;
               if (!this.frenzyActive && this.leaveOrdinaryWater(mc)) {
                  return;
               }
            }
            // Look straight out over the water.
            if (!Human.turnTo(this.look, this.islandFishingSpot.yaw(), this.islandFishingSpot.pitch())) {
               return;
            }
         } else if (++this.outOfWaterTicks > 60 && this.player.onGround()) {
            this.beginShoreSearch(mc, false);
            this.arrivalChecked = true;
            this.delay = Human.reaction(10, 20);
            message(mc, "Out of the water. Walking back in.");
            return;
         }
      } else if (this.islandFishingSpot != null) {
         if (this.player.position().distanceToSqr(this.islandFishingSpot.feet()) > 1.0 || this.player.isInWater()) {
            if (mc.options.keyUp.isDown() || mc.options.keyDown.isDown() || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown()
               || mc.options.keyJump.isDown()) {
               // Walked off by hand: the player has taken over.
               this.stopForGood(mc, "You moved off the island fishing spot. Aim at the water and press F8 to resume.");
            } else {
               this.stop(mc, "You were moved off the island fishing spot.");
            }
            return;
         }

         if (!this.aim(this.islandFishingSpot.yaw(), this.islandFishingSpot.pitch())) {
            return;
         }
      }

      boolean waiting = this.delay > 0;
      if (waiting) {
         this.delay--;
      }

      if (waiting) {
         return;
      }
      // During a frenzy keep fishing until the inventory is completely full.
      int fishToSell = lowSpace ? this.countFish(false) : 0;
      // Once the inventory is full, the junk goes into /trash. Then, if the good fish alone still
      // leave 8 or fewer slots free, they are sold; otherwise fishing goes on until it is full
      // again. A full inventory with no junk left is sold straight away. Junk is never sold.
      boolean trash = full && this.trashDue();
      boolean saleCheck = this.saleCheckAfterTrash && !this.frenzyActive;
      boolean sell = !trash && fishToSell > 0 && (full || saleCheck && lowSpace);
      if (hook != null && hook == this.reeledBobber) {
         // The server has not taken the bobber back yet (lag): give it up to two seconds in all.
         if (++this.reelWaitTicks > REEL_TIMEOUT_TICKS) {
            this.stop(mc, "Reel-in was sent, but the bobber stayed out. Reel it in manually and press F8.");
         }
      } else if (hook == null) {
         this.reeledBobber = null;
         this.splashedBobber = null;
         if (saleCheck) {
            this.saleCheckAfterTrash = false;
         }
         // Junk into /trash first (never thrown into the water), then sell what is left if space is
         // still short. Not during a frenzy, which keeps casting until the inventory is full.
         if (trash) {
            this.startTrash(mc);
         } else if (sell) {
            CloudBridge.onAutoSell(this.freeSlots(), fishToSell);
            this.startSelling(mc, true);
         } else if (full) {
            this.stopForGood(mc, "Inventory full and there are no fish to sell. Clear some space and press F8.");
         } else if (!this.frenzyActive && hand == InteractionHand.MAIN_HAND && this.multipliersDue()) {
            this.startMultipliers(mc);
         } else {
            this.useRod(mc, hand);
            this.delay = 20;
            this.dryTicks = 0;
         }
      } else if (sell || full || trash) {
         this.reel(mc, hand, hook);
      } else if (hook.level().getFluidState(hook.blockPosition()).is(FluidTags.WATER)) {
         this.dryTicks = 0;
      } else if (++this.dryTicks > 120) {
         this.stop(mc, "The bobber is out of water. Aim over water and press F8 again.");
      }
   }

   // ---------------------------------------------------------------- Temporary multipliers

   static boolean isX3Multiplier(ItemStack stack) {
      return !stack.isEmpty() && X3_MULTIPLIER.matcher(FishingMathGame.clean(stack.getHoverName().getString())).matches();
   }

   /** x3 multipliers are kept, a full stack of them; only a second stack beside a full one is thrown away. */
   private boolean keepMultiplier(int inventorySlot) {
      Inventory inventory = this.player.getInventory();
      ItemStack stack = inventory.getItem(inventorySlot);
      if (!isX3Multiplier(stack)) {
         return false;
      }
      for (int i = 0; i < 36; i++) {
         ItemStack other = inventory.getItem(i);
         if (i != inventorySlot && isX3Multiplier(other) && other.getCount() >= other.getMaxStackSize()) {
            return false;
         }
      }
      return true;
   }

   private int countX3Multipliers() {
      int count = 0;
      Inventory inventory = this.player.getInventory();
      for (int i = 0; i < 36; i++) {
         if (isX3Multiplier(inventory.getItem(i))) {
            count += inventory.getItem(i).getCount();
         }
      }
      return count;
   }

   private boolean multipliersDue() {
      return System.currentTimeMillis() >= this.nextMultiplierAt && this.countX3Multipliers() > 0;
   }

   private void startMultipliers(Minecraft mc) {
      this.phase = AutoFishClient.Phase.MULTIPLIER;
      this.multiplierState = 1;
      this.multiplierWait = 0;
      this.multiplierFailures = 0;
      this.multiplierSwaps = 0;
      this.multiplierMaxed = false;
      this.multiplierApplied = false;
      this.multipliersUsed = 0;
      this.multiplierRodSlot = this.player.getInventory().getSelectedSlot();
      this.delay = Human.reaction(6, 12);
      message(mc, "Using x3 temporary multipliers.");
   }

   /**
    * Right-click an x3 multiplier, press Confirm in the "Use Multiplier?" menu, and repeat until
    * the server says the maximum is reached or none are left. Then back to the rod and fishing.
    */
   private void useMultipliers(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      boolean menuOpen = screen != null && screen.getMenu() != this.player.inventoryMenu;
      if (this.multiplierMaxed || this.multiplierFailures >= 3) {
         this.finishMultipliers(mc, menuOpen);
         return;
      }
      Inventory inventory = this.player.getInventory();
      switch (this.multiplierState) {
         case 1 -> {
            // Get an x3 multiplier into the hotbar and hold it.
            if (menuOpen) {
               this.closeMenu(true);
               this.delay = Human.reaction(6, 10);
               return;
            }
            if (mc.gui.screen() != null) {
               return;
            }
            int slot = -1;
            for (int i = 0; i < 36 && slot < 0; i++) {
               if (isX3Multiplier(inventory.getItem(i))) {
                  slot = i;
               }
            }
            if (slot < 0) {
               this.finishMultipliers(mc, false);
               return;
            }
            if (slot >= 9) {
               if (this.multiplierSwaps >= 3) {
                  // The server keeps undoing the move (a locked hotbar item?): try again in a while.
                  this.multiplierFailures = 3;
                  return;
               }
               // Each try uses another hotbar slot, in case the last one was refused.
               this.moveToHotbar(mc, slot, this.multiplierSwaps++);
               this.delay = Human.reaction(5, 9);
               return;
            }
            if (inventory.getSelectedSlot() != slot) {
               inventory.setSelectedSlot(slot);
               this.delay = Human.reaction(4, 8);
               return;
            }
            this.multiplierCountBefore = this.countX3Multipliers();
            InteractionResult result = mc.gameMode.useItem(this.player, InteractionHand.MAIN_HAND);
            if (result.consumesAction()) {
               this.player.swing(InteractionHand.MAIN_HAND);
            }
            this.multiplierState = 2;
            this.multiplierWait = 60;
         }
         case 2 -> {
            // Wait for the menu (or for the multiplier to be used straight away), then Confirm.
            if (this.countX3Multipliers() < this.multiplierCountBefore) {
               this.multiplierUsed(menuOpen);
               return;
            }
            if (menuOpen && screen.getMenu().getCarried().isEmpty()) {
               VendorMenu menu = this.describe(screen);
               Slot confirm = menu.loaded() ? menu.confirmButton() : null;
               if (confirm != null) {
                  if (!this.settled(5, 10)) {
                     return;
                  }
                  this.settling = false;
                  this.clickVendorSlot(mc, screen, confirm.index);
                  this.multiplierState = 3;
                  this.multiplierWait = 60;
                  return;
               }
            }
            if (--this.multiplierWait <= 0) {
               this.multiplierFailures++;
               this.closeMenu(menuOpen);
               this.multiplierState = 1;
               this.delay = Human.reaction(10, 20);
            }
         }
         case 3 -> {
            // After Confirm: the multiplier is used up, or the server said no (handled above).
            if (this.countX3Multipliers() < this.multiplierCountBefore) {
               this.multiplierUsed(menuOpen);
            } else if (--this.multiplierWait <= 0) {
               this.multiplierFailures++;
               this.closeMenu(menuOpen);
               this.multiplierState = 1;
               this.delay = Human.reaction(10, 20);
            }
         }
         default -> this.finishMultipliers(mc, menuOpen);
      }
   }

   private void multiplierUsed(boolean menuOpen) {
      if (!this.multiplierApplied) {
         this.multiplierApplied = true;
         this.multiplierFirstApplied = System.currentTimeMillis();
      }
      this.multipliersUsed++;
      this.multiplierFailures = 0;
      this.multiplierSwaps = 0;
      this.closeMenu(menuOpen);
      this.multiplierState = 1;
      this.delay = Human.reaction(10, 18);
   }

   private void closeMenu(boolean menuOpen) {
      if (menuOpen) {
         this.player.closeContainer();
      }
   }

   /**
    * Swaps an inventory item into a hotbar slot that is not the rod's, as a hotbar-key swap does.
    * {@code skip} passes over that many usable slots, so a retry picks a different one.
    */
   private void moveToHotbar(Minecraft mc, int inventorySlot, int skip) {
      Inventory inventory = this.player.getInventory();
      int target = -1;
      int passed = 0;
      for (int i = 0; i < 9 && target < 0; i++) {
         if (i != this.multiplierRodSlot && inventory.getItem(i).isEmpty() && passed++ >= skip) {
            target = i;
         }
      }
      // No free hotbar slot: swap with a fish first (those can be moved), then with anything but a rod.
      for (int pass = 0; pass < 2 && target < 0; pass++) {
         for (int i = 8; i >= 0 && target < 0; i--) {
            ItemStack item = inventory.getItem(i);
            boolean usable = i != this.multiplierRodSlot && !item.isEmpty() && !(item.getItem() instanceof FishingRodItem)
               && CatchFilter.isFish(item) == (pass == 0);
            if (usable && passed++ >= skip) {
               target = i;
            }
         }
      }
      if (target < 0) {
         this.multiplierFailures = 3;
         return;
      }
      InventoryMenu menu = this.player.inventoryMenu;
      for (Slot slot : menu.slots) {
         if (slot.container == inventory && slot.getContainerSlot() == inventorySlot) {
            mc.gameMode.handleContainerInput(menu.containerId, slot.index, target, ContainerInput.SWAP, this.player);
            return;
         }
      }
      this.multiplierFailures = 3;
   }

   private void finishMultipliers(Minecraft mc, boolean menuOpen) {
      this.closeMenu(menuOpen);
      this.player.getInventory().setSelectedSlot(this.multiplierRodSlot);
      this.nextMultiplierAt = System.currentTimeMillis() + MULTIPLIER_CHECK_MS;
      String result = this.multipliersUsed > 0 ? "Used " + this.multipliersUsed + " x3 multiplier" + (this.multipliersUsed == 1 ? "" : "s") : "No multiplier used";
      String why = this.multiplierMaxed ? " (maximum reached)." : this.countX3Multipliers() == 0 ? " (none left)." : ".";
      message(mc, result + why + " Back to fishing.");
      this.multiplierState = 0;
      this.settling = false;
      this.phase = AutoFishClient.Phase.FISH;
      this.delay = Human.reaction(8, 16);
      this.dryTicks = 0;
   }

   /** A multiplier round cut short (stopped, or moved by the server): close its menu and hold the rod again. */
   private void endMultiplierRound(Minecraft mc) {
      if (this.multiplierState != 0 && this.player != null) {
         AbstractContainerScreen<?> screen = this.vendorScreen(mc);
         if (this.multiplierState >= 2 && screen != null && screen.getMenu() != this.player.inventoryMenu
            && !FishingMathGame.looksLikeMathGame(screen.getMenu(), this.player.getInventory())) {
            this.player.closeContainer();
         }
         Inventory inventory = this.player.getInventory();
         if (this.multiplierRodSlot >= 0 && this.multiplierRodSlot < 9 && inventory.getItem(this.multiplierRodSlot).getItem() instanceof FishingRodItem) {
            inventory.setSelectedSlot(this.multiplierRodSlot);
         }
      }
      this.multiplierState = 0;
   }

   // ---------------------------------------------------------------- /trash

   /** After /trash failed (no menu, or a menu that was not empty), wait this long before trying again. */
   private static final long TRASH_RETRY_MS = TimeUnit.MINUTES.toMillis(5);
   private int trashState;
   private int trashWait;
   /** Ticks spent in this /trash step; it gives up after 30 seconds whatever happens. */
   private int trashTicks;
   private int trashMoved;
   private int trashSource = -1;
   private ItemStack trashStackBefore = ItemStack.EMPTY;
   private final Set<Integer> trashSkipped = new HashSet<>();
   private long trashRetryAt;
   /** Just after /trash: sell if the good fish still leave 8 or fewer slots free. */
   private boolean saleCheckAfterTrash;
   /** This /trash round: how many tries so far, and how many junk items there were at the start. */
   private final TrashRounds trashRounds = new TrashRounds();
   /** This try already looked the inventory over a second time before closing the menu. */
   private boolean trashRescanned;
   /** After junk is still left from both /trash tries, wait this long before the next round. */
   private static final long TRASH_STUCK_RETRY_MS = TimeUnit.MINUTES.toMillis(1);

   /** An item in the player's inventory (main 36 slots) that is junk: what the mod used to throw out. */
   private boolean isTrash(Slot slot) {
      int index = slot.getContainerSlot();
      return slot.container == this.player.getInventory() && index >= 0 && index < 36 && slot.hasItem() && slot.mayPickup(this.player)
         && CatchFilter.classify(slot.getItem()) == CatchFilter.Decision.DROP && !this.keepMultiplier(index);
   }

   /** Junk items (counted, not slots) in the inventory right now. */
   private int junkCount() {
      int count = 0;
      for (Slot slot : this.player.inventoryMenu.slots) {
         if (this.isTrash(slot)) {
            count += slot.getItem().getCount();
         }
      }
      return count;
   }

   private boolean trashDue() {
      if (System.currentTimeMillis() < this.trashRetryAt) {
         return false;
      }
      for (Slot slot : this.player.inventoryMenu.slots) {
         if (this.isTrash(slot)) {
            return true;
         }
      }
      return false;
   }

   private void startTrash(Minecraft mc) {
      this.phase = AutoFishClient.Phase.TRASH;
      this.trashRounds.start(this.junkCount());
      this.trashRescanned = false;
      this.trashState = 1;
      this.trashMoved = 0;
      this.trashSource = -1;
      this.trashSkipped.clear();
      this.trashTicks = 0;
      this.delay = Human.reaction(4, 8);
   }

   /**
    * /trash opens a menu; every junk item goes in with a shift-click, and closing the menu deletes
    * them. Nothing is ever thrown on the ground or into the water. Then, once the server has had
    * time to answer, the inventory is checked again: a click the server dropped (lag) leaves junk
    * behind, so /trash is always done twice in a row (see {@link TrashRounds}). Inside
    * each try, before the menu is closed, the inventory is looked over once more after a short wait,
    * and junk the server put back is clicked in again. Then back to fishing, or to selling.
    */
   private void useTrash(Minecraft mc) {
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      boolean menuOpen = screen != null && screen.getMenu() != this.player.inventoryMenu
         && !FishingMathGame.looksLikeMathGame(screen.getMenu(), this.player.getInventory());
      if (++this.trashTicks > 600 && (!menuOpen || screen.getMenu().getCarried().isEmpty())) {
         this.trashFailed(mc, menuOpen, "/trash took too long.");
         return;
      }
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      switch (this.trashState) {
         case 1 -> {
            if (menuOpen && this.trashRounds.tries() > 0) {
               // The menu of an earlier /trash opened late (lag): use it.
               this.trashState = 2;
               return;
            }
            if (mc.gui.screen() != null) {
               // A screen of the player's own (chat, say): wait for it.
               return;
            }
            this.player.connection.sendCommand("trash");
            this.trashState = 2;
            this.trashWait = 100;
         }
         case 2 -> {
            if (!menuOpen) {
               if (--this.trashWait <= 0) {
                  // Maybe only lag: count it as a try and check the inventory, which sends /trash again.
                  this.closeTrashAndCheck();
               }
               return;
            }
            // Only an empty menu is taken for the trash one: never put junk in a menu that holds anything.
            for (Slot slot : screen.getMenu().slots) {
               if (slot.container != this.player.getInventory() && slot.hasItem()) {
                  this.trashFailed(mc, true, "The menu /trash opened was not empty, so nothing was put in it.");
                  return;
               }
            }
            this.trashState = 3;
            this.delay = Human.reaction(6, 10);
         }
         case 3 -> {
            if (!menuOpen) {
               // Closed by someone else: whatever went in is gone; the check after it does the rest.
               this.closeTrashAndCheck();
               return;
            }
            AbstractContainerMenu menu = screen.getMenu();
            if (this.trashSource >= 0) {
               // Did the last shift-click move it?
               ItemStack now = menu.getSlot(this.trashSource).getItem();
               if (now.isEmpty() || now.getCount() < this.trashStackBefore.getCount() || !ItemStack.isSameItem(now, this.trashStackBefore)) {
                  this.trashMoved += this.trashStackBefore.getCount() - (ItemStack.isSameItem(now, this.trashStackBefore) ? now.getCount() : 0);
               } else {
                  this.trashSkipped.add(this.trashSource);
               }
               this.trashSource = -1;
            }
            if (!menu.getCarried().isEmpty()) {
               return;
            }
            boolean room = false;
            for (Slot slot : menu.slots) {
               room |= slot.container != this.player.getInventory() && !slot.hasItem();
            }
            Slot next = null;
            for (Slot slot : menu.slots) {
               if (next == null && !this.trashSkipped.contains(slot.index) && this.isTrash(slot)) {
                  next = slot;
               }
            }
            if (next == null && room && !this.trashRescanned) {
               // Looks done: wait a moment and look again, in case the server put some back (lag).
               this.trashRescanned = true;
               this.trashSkipped.clear();
               this.delay = 12;
               return;
            }
            if (next == null || !room) {
               this.closeTrashAndCheck();
               return;
            }
            this.trashSource = next.index;
            this.trashStackBefore = next.getItem().copy();
            mc.gameMode.handleContainerInput(menu.containerId, next.index, 0, ContainerInput.QUICK_MOVE, this.player);
            this.delay = Human.reaction(4, 8);
         }
         case 4 -> {
            // Closed: give the server time to answer, then look at what is really left.
            if (menuOpen) {
               this.player.closeContainer();
               return;
            }
            if (--this.trashWait > 0) {
               return;
            }
            int left = this.junkCount();
            if (this.trashRounds.again()) {
               // The second /trash, for anything lag left behind.
               this.trashState = 1;
               this.trashMoved = 0;
               this.trashSource = -1;
               this.trashSkipped.clear();
               this.trashRescanned = false;
               this.trashTicks = 0;
               this.delay = Human.reaction(6, 12);
            } else {
               this.finishTrash(mc, left);
            }
         }
         default -> this.finishTrash(mc, this.junkCount());
      }
   }

   /** One /trash try is over: close its menu (which deletes what is in it) and check the inventory a little later. */
   private void closeTrashAndCheck() {
      if (this.player.containerMenu != this.player.inventoryMenu
         && !FishingMathGame.looksLikeMathGame(this.player.containerMenu, this.player.getInventory())) {
         this.player.closeContainer();
      }
      this.trashRounds.tried();
      this.trashSource = -1;
      this.trashState = 4;
      this.trashWait = TrashRounds.CHECK_AFTER_TICKS;
      this.delay = 0;
   }

   private void finishTrash(Minecraft mc, int left) {
      if (this.player.containerMenu != this.player.inventoryMenu
         && !FishingMathGame.looksLikeMathGame(this.player.containerMenu, this.player.getInventory())) {
         this.player.closeContainer();
      }
      // Now that the junk is gone: sell if the good fish alone leave 8 or fewer slots free.
      this.saleCheckAfterTrash = true;
      int gone = this.trashRounds.gone(left);
      if (left == 0) {
         message(mc, "Put " + gone + " junk item" + (gone == 1 ? "" : "s") + " in /trash. Only good fish left.");
      } else {
         // Still some left after both tries: fish (and sell) meanwhile, then try again.
         this.trashRetryAt = System.currentTimeMillis() + TRASH_STUCK_RETRY_MS;
         message(mc, "Put " + gone + " junk item" + (gone == 1 ? "" : "s") + " in /trash, but " + left
            + " would not go in after 2 tries. Trying again in 1 min.");
      }
      this.trashState = 0;
      this.trashSource = -1;
      this.phase = AutoFishClient.Phase.FISH;
      this.delay = Human.reaction(8, 14);
      this.dryTicks = 0;
   }

   private void trashFailed(Minecraft mc, boolean menuOpen, String why) {
      if (menuOpen) {
         this.player.closeContainer();
      }
      this.trashRetryAt = System.currentTimeMillis() + TRASH_RETRY_MS;
      message(mc, why + " Trying again in 5 min; the junk stays in the inventory meanwhile.");
      this.trashState = 0;
      this.trashSource = -1;
      this.phase = AutoFishClient.Phase.FISH;
      this.delay = Human.reaction(8, 14);
      this.dryTicks = 0;
   }

   /** The /trash step cut short (stopped, or moved by the server): close its menu if it is open. */
   private void endTrash() {
      if (this.trashState >= 2 && this.player != null && this.player.containerMenu != this.player.inventoryMenu
         && !FishingMathGame.looksLikeMathGame(this.player.containerMenu, this.player.getInventory())) {
         this.player.closeContainer();
      }
      this.trashState = 0;
      this.trashSource = -1;
   }

   // ---------------------------------------------------------------- Feeding Frenzy

   /** Titles and subtitles, which do not come through the chat events. */
   public static void onScreenText(Component text) {
      if (text != null) {
         SESSION.onGameMessage(text);
      }
   }

   /** A message about sailing to (or arriving at) the void island. */
   static boolean mentionsVoidIsland(String raw) {
      String text = CatchFilter.clean(raw);
      String letters = letters(raw);
      if (!VOID_WORD.matcher(text).find() && !letters.contains("voidisland")) {
         return false;
      }
      for (String word : new String[]{"island", "sail", "travel", "welcome", "arriv", "teleport", "voyage", "boat", "ship", "dock", "head"}) {
         if (letters.contains(word)) {
            return true;
         }
      }
      return false;
   }

   private void onGameMessage(Component text) {
      String letters = letters(text.getString());
      if (mentionsVoidIsland(text.getString())) {
         this.lastVoidMessageAt = System.nanoTime();
         this.voidMessageSinceArrival = true;
      }
      if (letters.contains("crate") && !letters.contains("remain")
         && (letters.contains("castonto") || letters.contains("fromthewater") || letters.contains("rises") || letters.contains("chain"))) {
         // Only remembered for the report: casting starts when the chain counter is on screen.
         this.crateChat = text.getString();
      } else if (letters.contains("alreadyatthemaximumtemporarymultiplier")) {
         this.multiplierMaxed = true;
      } else if (letters.contains("feedingfrenzyready")) {
         // The same "ready" can come as a chat line and as a title: once the click is under way or just done, it is that one.
         boolean repeat = this.frenzyStep >= 0 || this.frenzyActive && this.frenzyTicks < 20;
         if (!repeat) {
            this.frenzyReady = this.phase != AutoFishClient.Phase.OFF && this.phase != AutoFishClient.Phase.MINE_COAL;
         }
      } else if (this.frenzyActive && letters.contains("frenzy")
         && (letters.contains("ended") || letters.contains("over") || letters.contains("expired") || letters.contains("woreoff"))) {
         this.endFrenzy(Minecraft.getInstance(), "Feeding Frenzy over. Back to normal fishing.");
      }
   }

   /**
    * Sneak + left-click with the rod, one step per tick: hold sneak, click once while it is held,
    * then let go and wait a moment so the server sees the player standing before any right-click.
    */
   private void stepFrenzyActivation(Minecraft mc) {
      int step = this.frenzyStep++;
      this.sneak = step < 7;
      if (step == 3) {
         this.leftClick(mc);
      }
      if (step >= 11) {
         this.frenzyStep = -1;
         this.sneak = false;
         this.frenzyActive = true;
         this.frenzyTicks = 0;
         this.frenzyLastCatch = 0;
         this.frenzyItems = this.totalItems();
         this.delay = 0;
         message(mc, "Feeding Frenzy unleashed! Fishing as fast as possible.");
      }
   }

   /** A left-click the way the game sends one: at the block in the crosshair if any, and an arm swing. */
   private void leftClick(Minecraft mc) {
      HitResult hit = mc.hitResult;
      if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK && !mc.level.getBlockState(block.getBlockPos()).isAir()) {
         mc.gameMode.startDestroyBlock(block.getBlockPos(), block.getDirection());
         mc.gameMode.stopDestroyBlock();
      }
      this.player.swing(InteractionHand.MAIN_HAND);
   }

   /** Ends the frenzy when nothing has been caught for a while, or after its longest possible time. */
   private void trackFrenzy(Minecraft mc) {
      if (!this.frenzyActive) {
         return;
      }
      this.frenzyTicks++;
      int items = this.totalItems();
      if (items > this.frenzyItems) {
         this.frenzyLastCatch = this.frenzyTicks;
      }
      this.frenzyItems = items;
      if (this.frenzyTicks > FRENZY_MAX_TICKS || this.frenzyTicks - this.frenzyLastCatch > FRENZY_NO_CATCH_TICKS) {
         this.endFrenzy(mc, "Feeding Frenzy over. Back to normal fishing.");
      }
   }

   private void endFrenzy(Minecraft mc, String text) {
      if (this.frenzyActive) {
         this.frenzyActive = false;
         message(mc, text);
      }
   }

   private int totalItems() {
      int total = 0;
      for (ItemStack stack : this.player.getInventory().getNonEquipmentItems()) {
         total += stack.getCount();
      }
      return total;
   }

   private static String letters(String raw) {
      StringBuilder out = new StringBuilder();
      FishingMathGame.clean(raw).codePoints().filter(Character::isLetter).forEach(out::appendCodePoint);
      return out.toString();
   }

   public static boolean shouldSneak() {
      Minecraft mc = Minecraft.getInstance();
      return SESSION.sneak && SESSION.phase == AutoFishClient.Phase.FISH && hasActiveSession(mc) && mc.gui.screen() == null;
   }

   /** Empty slots in the main inventory and hotbar. */
   private int freeSlots() {
      Inventory inventory = this.player.getInventory();
      int free = 0;
      for (int i = 0; i < 36; i++) {
         if (inventory.getItem(i).isEmpty()) {
            free++;
         }
      }
      return free;
   }

   public static boolean handleContainerKey(KeyEvent key, AbstractContainerScreen<?> screen, Slot hovered) {
      Minecraft mc = Minecraft.getInstance();
      if (SESSION.sellKey == null || !hasWorld(mc)) {
         return false;
      } else if (SESSION.mineToggle.matches(key) && SESSION.phase == AutoFishClient.Phase.MINE_COAL) {
         SESSION.stopForGood(mc, "Coal mining off.");
         return true;
      } else if (SESSION.toggle.matches(key) && (SESSION.phase != AutoFishClient.Phase.OFF || SESSION.retryAt != 0L)) {
         // The player's own stop, also while waiting to start again by itself: it stays off.
         SESSION.stopForGood(mc, "Autofishing off.");
         return true;
      } else if (SESSION.sellKey.matches(key) && SESSION.isSelling()) {
         SESSION.stopForGood(mc, "Selling cancelled.");
         return true;
      } else {
         return false;
      }
   }

   // ---------------------------------------------------------------- Void island: fishing in the water

   /** Fish from inside the water, facing {@code yaw} (away from the island, into open water). */
   private void startWaterFishing(Minecraft mc, float yaw, String text) {
      this.resetWalkingPath();
      this.walk = false;
      this.enteringWater = false;
      this.returnIntoWater = false;
      this.waterFishing = true;
      this.waterEntryFailures = 0;
      this.outOfWaterTicks = 0;
      this.islandFishingSpot = new ShoreSpotFinder.Spot(this.player.position(), yaw, ShoreSpotFinder.WATER_PITCH);
      this.phase = AutoFishClient.Phase.FISH;
      this.reeledBobber = null;
      this.splashedBobber = null;
      this.delay = Human.reaction(8, 16);
      this.dryTicks = 0;
      message(mc, text);
   }

   /** At the edge (the spot in {@code islandFishingSpot}): turn to the water and walk off into it. */
   private void startEnteringWater(Minecraft mc) {
      this.resetWalkingPath();
      this.phase = AutoFishClient.Phase.ENTER_WATER;
      this.waterEntryTicks = 0;
      this.fallTicks = 0;
      this.entryEdgeY = this.player.getY();
      // Remembered, to come back here and go in again after selling.
      this.waterEntrySpot = this.islandFishingSpot;
      this.waterEntryLevel = mc.level;
      this.delay = Human.reaction(3, 8);
   }

   /** Turn to face the water, then walk straight off the edge and drop in. */
   private void enterWater(Minecraft mc) {
      if (this.player.isInWater()) {
         this.startWaterFishing(mc, this.islandFishingSpot.yaw(), "In the water. Fishing here.");
         return;
      }
      if (++this.waterEntryTicks > WATER_ENTRY_TICKS) {
         this.retryWaterEntry(mc, "Could not get into the water from here.");
         return;
      }
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      if (this.player.onGround()) {
         if (this.player.getY() < this.entryEdgeY - 1.5) {
            this.retryWaterEntry(mc, "Landed on ground instead of in the water.");
            return;
         }
         // Face the water first, then hold W until the ground runs out.
         if (this.fallTicks == 0 && !Human.turnTo(this.look, this.islandFishingSpot.yaw(), 20.0F)) {
            return;
         }
         this.fallTicks = 1;
         this.walk = true;
         this.walkingInput = new Vec2(0.0F, 1.0F);
      } else {
         // Off the edge: let go of W and drop.
         this.fallTicks++;
         this.walk = false;
         this.walkingInput = Vec2.ZERO;
      }
   }

   /** Walking into the water did not work here: look for another way in, once. */
   private void retryWaterEntry(Minecraft mc, String why) {
      this.waterEntrySpot = null;
      this.waterEntryLevel = null;
      if (++this.waterEntryFailures > 1) {
         this.stop(mc, why + " Walk into the water and press F8.");
         return;
      }
      this.beginShoreSearch(mc, false);
      this.arrivalChecked = true;
      this.delay = Human.reaction(10, 20);
      message(mc, why + " Looking for another way in.");
   }

   /** Starts a selling trip; from inside the water, /fishing first to get back up onto the island. */
   private void startSelling(Minecraft mc, boolean resume) {
      // A frenzy is long over by the time the trip is done; one not clicked yet stays ready for afterwards.
      this.frenzyReady |= this.frenzyStep >= 0 && this.frenzyStep <= 3;
      this.frenzyStep = -1;
      this.sneak = false;
      this.frenzyActive = false;
      this.returnIntoWater = false;
      this.sellFromWater = this.player.isInWater() && (this.waterFishing || this.onVoidIsland(mc));
      if (this.sellFromWater) {
         this.resumeFishing = resume;
         this.phase = AutoFishClient.Phase.LEAVE_WATER;
         this.leaveAttempts = 0;
         this.delay = Human.reaction(4, 10);
         this.sendLeaveCommand(mc);
         return;
      }
      this.startVendorTrip(mc, resume);
   }

   private void sendLeaveCommand(Minecraft mc) {
      this.leaveAttempts++;
      this.leaveFrom = this.player.position();
      this.leaveMoved = false;
      this.leavingWater = true;
      this.commandWait = FISHING_COMMAND_WAIT;
      this.lastFishingCommandAt = System.nanoTime();
      this.player.connection.sendCommand("fishing");
      message(mc, "Time to sell. Sent /fishing to get out of the water.");
   }

   /** Waits for /fishing to put us back on the island, then goes to sell. */
   private void leaveWater(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      boolean moved = this.leaveMoved || this.leaveFrom != null && this.player.position().distanceToSqr(this.leaveFrom) > 4.0;
      if (moved && !this.player.isInWater() && this.player.onGround()) {
         this.lastPosition = this.player.position();
         this.startVendorTrip(mc, this.resumeFishing);
         return;
      }
      if (--this.commandWait > 0) {
         return;
      }
      if (this.leaveAttempts < MAX_FISHING_COMMANDS) {
         this.sendLeaveCommand(mc);
      } else {
         this.stop(mc, "/fishing did not get you out of the water. Sell, then press F8.");
      }
   }

   /** The crate is cast at from above the water: true while swimming up for that. */
   public static boolean shouldSwimUp() {
      Minecraft mc = Minecraft.getInstance();
      return SESSION.phase == AutoFishClient.Phase.CRATE && SESSION.waterFishing && SESSION.crateState >= 0 && SESSION.crateState < 9
         && hasActiveSession(mc) && mc.gui.screen() == null && SESSION.player.isInWater();
   }

   /** The eye is in a water block, where a cast turns into a bobber at once instead of flying. */
   private boolean eyeInWater(Minecraft mc) {
      return mc.level.getFluidState(BlockPos.containing(this.player.getX(), this.player.getEyeY(), this.player.getZ())).is(FluidTags.WATER);
   }

   // ---------------------------------------------------------------- Chained crate

   /**
    * The crate's chain counter ("Chains: 5/6 | 21s") wherever the server shows it: a boss bar,
    * a title or action bar text, or floating text in the world. Null when there is no crate.
    */
   private int[] chainCounter(Minecraft mc) {
      int[] chains = BossBars.chains();
      if (chains != null) {
         return chains;
      }
      // Floating text: the entities around are looked through every few ticks, every tick during a crate.
      if (this.phase == AutoFishClient.Phase.CRATE || this.clock - this.chainLabelScanAt >= 5L) {
         this.chainLabelScanAt = this.clock;
         this.chainLabel = Crate.chainLabel(mc.level, this.player);
      }
      Entity label = this.chainLabel;
      if (label != null && !label.isRemoved() && label.level() == mc.level) {
         return BossBars.chains(Crate.textOf(label));
      }
      return null;
   }

   /** A crate is out right now (its chain counter is showing) and has not been dealt with yet. */
   private boolean crateSignalled(Minecraft mc) {
      long now = this.clock;
      if (this.chainCounter(mc) == null) {
         // Wait for the counter to be gone a moment before a new crate can start.
         if (++this.crateCounterGoneTicks > 60) {
            this.crateHandled = false;
         }
         return false;
      }
      this.crateCounterGoneTicks = 0;
      if (this.crateHandled || now < this.crateIgnoreUntil) {
         return false;
      }
      if (now - this.crateSignalAt > 20 * 60) {
         this.crateSignalAt = now;
      }
      return true;
   }

   private void startCrate(Minecraft mc, InteractionHand hand) {
      this.phase = AutoFishClient.Phase.CRATE;
      this.crateState = 0;
      this.crateWait = 0;
      this.crateFindTries = 0;
      this.crateCasts = 0;
      this.crateHooked = 0;
      this.crateChainsSeen = false;
      this.crateCounterMissing = 0;
      this.crateFirstChains = null;
      this.crateReported = false;
      this.crateTarget = null;
      this.crateShotBlock = null;
      this.crateMissed.clear();
      this.crateBias = Vec3.ZERO;
      if (this.islandFishingSpot != null) {
         this.crateReturnYaw = this.islandFishingSpot.yaw();
         this.crateReturnPitch = this.islandFishingSpot.pitch();
      } else {
         this.crateReturnYaw = this.player.getYRot();
         this.crateReturnPitch = this.player.getXRot();
      }
      if (this.lastBobberPosition == null || this.lastBobberPosition.distanceToSqr(this.player.position()) > 40.0 * 40.0) {
         this.lastBobberPosition = this.player.position().add(this.player.getLookAngle().scale(6.0));
      }
      FishingHook hook = this.player.fishing;
      if (hook != null) {
         this.useRod(mc, hand);
         this.crateState = -1;
      }
      this.delay = Human.reaction(4, 8);
      message(mc, "Chained crate! Casting at it to break the chains.");
   }

   private void crate(Minecraft mc) {
      InteractionHand hand = this.rodHand();
      if (hand == null) {
         this.stopForGood(mc, "Autofishing stopped. Hold a fishing rod to resume.");
         return;
      }
      long now = this.clock;
      FishingHook hook = this.player.fishing;
      int[] chains = this.chainCounter(mc);
      this.crateCounterMissing = chains == null ? this.crateCounterMissing + 1 : 0;
      if (chains != null) {
         this.crateChainsSeen = true;
         if (this.crateFirstChains == null) {
            this.crateFirstChains = chains;
         }
      }
      if (this.crateState < 9) {
         String done = this.crateDone(mc, now, chains);
         if (done != null) {
            this.finishCrate(mc, done, done.startsWith("Crate freed") ? 20 * 10 : 20 * 30);
            return;
         }
      }
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      // Steps that need no wait run on in the same tick: bobber back -> aim -> cast.
      for (int pass = 0; pass < 3; pass++) {
         int before = this.crateState;
         switch (this.crateState) {
            case -1 -> {
               // Reeling in the line that was out when the crate appeared.
               if (hook == null) {
                  this.crateState = 0;
                  this.crateWait = 0;
               } else if (++this.crateWait > 40) {
                  this.finishCrate(mc, "Crate skipped: the bobber would not come back.", 20 * 30);
               }
            }
            case 0 -> {
               if (chains == null) {
                  // The counter is gone for the moment: no cast until it is back (crateDone ends the event if it stays gone).
                  return;
               }
               if (this.waterFishing && this.eyeInWater(mc)) {
                  // Swimming up (see shouldSwimUp): from under water the cast would not fly.
                  if (++this.crateWait > 200) {
                     this.finishCrate(mc, "Could not get above the water to cast at the crate.", 20 * 30);
                  }
                  return;
               }
               Crate.Target target = Crate.find(mc.level, this.player, this.lastBobberPosition, this.crateWatcher, this.crateSignalAt, now,
                  Crate.chainLabel(mc.level, this.player));
               if (target == null) {
                  if (++this.crateFindTries > 60) {
                     this.reportCrate(mc, null, "crate not found");
                     this.finishCrate(mc, "Could not find the crate, fishing normally. Details: config/world-autofish-crate-debug.txt", 20 * 30);
                  }
                  return;
               }
               this.crateFindTries = 0;
               this.crateTarget = target;
               this.crateShotBlock = null;
               Crate.Aim aim = null;
               if (target.crate() != null) {
                  // A crate built of blocks: cast at its bars or chains, else at the crate itself, with
                  // a throw that was followed through the air and seen to run into it.
                  Vec3 feet = this.player.position();
                  Crate.Flight flight = Crate.flight(mc.level, this.player, feet, this.player.getEyeHeight());
                  Crate.Parts world = Crate.parts(mc.level, java.util.Set.of());
                  Crate.Shot shot = Crate.shot(target.crate(), feet, this.player.getEyeHeight(), flight, this.crateMissed, world);
                  if (shot == null && !this.crateMissed.isEmpty()) {
                     // Every part was tried: start over with all of them.
                     this.crateMissed.clear();
                     shot = Crate.shot(target.crate(), feet, this.player.getEyeHeight(), flight, this.crateMissed, world);
                  }
                  if (shot != null) {
                     aim = shot.aim();
                     this.crateShotBlock = shot.block();
                  }
               }
               if (aim == null) {
                  Vec3 point = target.crate() != null ? Crate.nearestTop(mc.level, this.player, target.box()) : target.point().subtract(this.crateBias);
                  aim = Crate.aim(this.player.position(), this.player.getEyeHeight(), point, Crate.clear(mc.level, this.player, target.box()));
               }
               if (!this.crateReported) {
                  this.crateReported = true;
                  this.reportCrate(mc, target, aim == null ? "out of reach" : "aiming");
                  if (aim != null) {
                     // Say what is being cast at, so a wrong target shows at once.
                     message(mc, target.crate() == null ? "Casting at the crate (" + target.what() + ")."
                        : this.crateShotBlock == null ? "Casting at the top of the crate."
                        : target.crate().bars().contains(this.crateShotBlock) ? "Casting at the crate's iron bars." : "Casting at the crate itself.");
                  }
               }
               if (aim == null) {
                  this.finishCrate(mc, "The crate is out of casting range from here.", 20 * 30);
                  return;
               }
               this.crateAim = aim;
               this.crateState = 1;
               this.crateWait = 0;
            }
            case 1 -> {
               if (!Human.turnTo(this.look, this.crateAim.yaw(), this.crateAim.pitch()) || chains == null) {
                  return;
               }
               if (this.waterFishing && this.eyeInWater(mc)) {
                  // Bobbing at the surface: cast once the eye is above the water again.
                  if (++this.crateWait > 200) {
                     this.finishCrate(mc, "Could not get above the water to cast at the crate.", 20 * 30);
                  }
                  return;
               }
               this.useRod(mc, hand);
               this.crateCasts++;
               this.crateState = 2;
               this.crateWait = 0;
            }
            case 2 -> {
               // The cast is in the air: reel in once it hooks the crate or comes down.
               if (hook == null) {
                  if (++this.crateWait > 20) {
                     this.crateState = 0;
                     this.crateWait = 0;
                  }
                  return;
               }
               this.crateWait++;
               boolean hooked = hook.getHookedIn() != null;
               boolean landed = hook.level().getFluidState(hook.blockPosition()).is(FluidTags.WATER) || hook.onGround()
                  || this.crateWait > 4 && hook.getDeltaMovement().lengthSqr() < 1.0E-3;
               if (hooked || landed || this.crateWait > 50) {
                  if (hooked) {
                     this.crateHooked++;
                  } else if (this.crateShotBlock != null && this.crateTarget != null && this.crateTarget.crate() != null) {
                     // Came to rest away from the crate: aim at another part of it next time.
                     if (!this.crateTarget.crate().touches(hook.position())) {
                        this.crateMissed.add(this.crateShotBlock);
                     }
                  } else if (this.crateTarget != null && this.crateTarget.entity() == null && this.crateTarget.box() == null) {
                     // Learn from where it came down, so the next cast lands closer.
                     Vec3 miss = hook.position().subtract(this.crateTarget.point());
                     Vec3 bias = this.crateBias.add(miss.x * 0.7, 0.0, miss.z * 0.7);
                     this.crateBias = bias.length() > 3.0 ? bias.normalize().scale(3.0) : bias;
                  }
                  // Reel in at once, in this same tick: no wait after a hit (or a miss).
                  this.useRod(mc, hand);
                  this.reeledBobber = hook;
                  this.crateState = 3;
                  this.crateWait = 1;
               }
            }
            case 3 -> {
               if (hook != null && this.crateWait == 0) {
                  this.useRod(mc, hand);
                  this.reeledBobber = hook;
                  this.crateWait = 1;
               } else if (hook == null) {
                  // Bobber back: aim and cast again straight away.
                  this.crateState = 0;
                  this.crateWait = 0;
               } else if (++this.crateWait > 40) {
                  this.finishCrate(mc, "Crate skipped: the bobber would not come back.", 20 * 30);
               }
            }
            case 9 -> {
               // Over: reel in, turn back to the fishing water and carry on.
               if (hook != null) {
                  if (this.crateWait++ == 0) {
                     this.useRod(mc, hand);
                     this.reeledBobber = hook;
                  } else if (this.crateWait > 40) {
                     this.stop(mc, "The bobber would not come back after the crate. Reel in and press F8.");
                  }
                  return;
               }
               if (Human.turnTo(this.look, this.crateReturnYaw, this.crateReturnPitch)) {
                  this.phase = AutoFishClient.Phase.FISH;
                  this.reeledBobber = null;
                  this.splashedBobber = null;
                  this.delay = Human.reaction(8, 14);
                  this.dryTicks = 0;
               }
            }
            default -> this.crateState = 0;
         }
         if (this.delay > 0 || this.crateState == before || this.crateState != 0 && this.crateState != 1) {
            break;
         }
      }
   }

   /** Why the crate event is over, or null while it goes on. */
   private String crateDone(Minecraft mc, long now, int[] chains) {
      if (now - this.crateSignalAt > CRATE_MAX_TICKS) {
         return "Crate event timed out. Back to fishing.";
      }
      boolean between = this.crateState == 0 || this.crateState == 1;
      if (!between) {
         return null;
      }
      if (chains == null) {
         // Missing for a moment can be the counter being refreshed; missing for longer, the event is over.
         if (this.crateCounterMissing < CRATE_COUNTER_GONE_TICKS) {
            return null;
         }
         return this.crateCasts > 0 ? "Crate freed! Back to fishing." : "The crate's counter went away. Back to fishing.";
      }
      if (this.crateFirstChains != null) {
         int start = this.crateFirstChains[0];
         int total = chains[1];
         // The counter either counts down the chains left (6/6 ... 0/6) or counts up (0/6 ... 6/6).
         boolean countsUp = start == 0 || chains[0] > start;
         if (countsUp ? chains[0] >= total && this.crateCasts > 0 : chains[0] <= 0) {
            return "Crate freed! Back to fishing.";
         }
         if (chains[2] == 0) {
            return "Crate time is up. Back to fishing.";
         }
      }
      // While the counter shows, a target that is gone (a chain taken off, say) is just looked for again.
      int limit = this.crateChainsSeen ? CRATE_MAX_CASTS : CRATE_CASTS;
      if (this.crateCasts >= limit) {
         return "Cast at the crate " + this.crateCasts + " times. Back to fishing.";
      }
      return null;
   }

   private void finishCrate(Minecraft mc, String text, int ignoreTicks) {
      this.crateHandled = true;
      this.crateIgnoreUntil = this.clock + ignoreTicks;
      this.crateSignalAt = NO_CRATE;
      this.crateState = 9;
      this.crateWait = 0;
      this.delay = Human.reaction(4, 8);
      message(mc, text);
   }

   private void reportCrate(Minecraft mc, Crate.Target target, String outcome) {
      try {
         Crate.writeReport(FabricLoader.getInstance().getConfigDir(), mc.level, this.player, this.lastBobberPosition, this.crateWatcher,
            this.crateSignalAt, this.crateChat, target, outcome);
      } catch (RuntimeException e) {
         LOGGER.warn("Could not write the crate report", e);
      }
   }

   // ---------------------------------------------------------------- Selling trip

   private void startVendorTrip(Minecraft mc, boolean resume) {
      Entity npc = Pinkfin.find(mc.level, this.player);
      if (npc == null) {
         this.stop(mc, "Time to sell, but Captain Pinkfin is not in sight. Get closer and press F9.");
         return;
      }
      this.vendor = npc;
      this.resumeFishing = resume;
      this.leavingWater = false;
      if (this.islandFishingSpot != null) {
         this.fishingSpot = this.islandFishingSpot.feet();
         this.fishingYaw = this.islandFishingSpot.yaw();
         this.fishingPitch = this.islandFishingSpot.pitch();
      } else {
         this.fishingSpot = this.player.position();
         this.fishingYaw = this.player.getYRot();
         this.fishingPitch = this.player.getXRot();
      }
      this.fishBeforeTrip = this.countFish(false);
      this.saleRounds = 0;
      this.pathLegs = 0;
      this.openAttempts = 0;
      this.menuReopens = 0;
      this.reeledBobber = null;
      this.splashedBobber = null;
      this.vendorRootScreen = null;
      this.phase = AutoFishClient.Phase.TO_VENDOR;
      this.resetWalkingPath();
      this.delay = Human.reaction(6, 16);
      message(mc, "Walking to " + Pinkfin.NAME + " to sell " + this.fishBeforeTrip + " fish.");
   }

   private void walkToVendor(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      if (this.player.isInWater()) {
         this.stop(mc, "Selling stopped: you ended up in the water.");
         return;
      }
      if (!this.vendorPresent()) {
         this.vendor = Pinkfin.find(mc.level, this.player);
         this.resetWalkingPath();
         if (this.vendor == null) {
            this.stop(mc, "Lost sight of " + Pinkfin.NAME + ". Selling stopped.");
            return;
         }
      }
      if (this.player.onGround() && this.inReach(this.vendor)) {
         this.resetWalkingPath();
         this.phase = AutoFishClient.Phase.FACE_VENDOR;
         this.delay = Human.reaction(2, 6);
         return;
      }
      if (this.walkingPath.isEmpty() || this.walkingGoal == null || this.vendor.position().distanceToSqr(this.walkingGoal) > 4.0) {
         if (!this.planLeg(mc, this.vendor.position(), VENDOR_APPROACH_RADIUS)) {
            this.stop(mc, "Could not find a way to " + Pinkfin.NAME + " from here.");
         }
         return;
      }
      this.followPath(mc);
   }

   /**
    * Plans the next stretch of a walk, a few milliseconds of searching per tick (the player stands
    * still meanwhile, with {@code walkingPath} empty). False when there is no way on.
    */
   private boolean planLeg(Minecraft mc, Vec3 goal, double radius) {
      if (this.legSearch == null) {
         if (++this.pathLegs > MAX_PATH_LEGS) {
            return false;
         }
         this.legSearch = WalkPath.nearSearch(mc.level, this.player, goal, radius);
      }
      List<Vec3> path = this.legSearch.step(System.nanoTime() + LEG_SEARCH_NANOS);
      if (path == null) {
         return true;
      }
      this.legSearch = null;
      if (path.isEmpty()) {
         return false;
      }
      this.walkingPath = path;
      this.walkingGoal = goal;
      this.walkingStep = 0;
      this.walkingProgress.reset();
      this.replans = 0;
      return true;
   }

   /** Walks the current path; when it is used up the path is cleared so the next leg gets planned. */
   private void followPath(Minecraft mc) {
      this.walkingStep = WalkPath.advance(this.walkingPath, this.walkingStep, this.player.position(), this.player.onGround());
      if (this.walkingStep >= this.walkingPath.size()) {
         this.walkingPath = List.of();
         return;
      }
      this.steerAlongPath(mc);
      if (this.walkingStep >= this.walkingPath.size()) {
         this.walkingPath = List.of();
      }
   }

   private boolean vendorPresent() {
      return this.vendor != null && this.vendor.isAlive() && !this.vendor.isRemoved() && this.vendor.level() == this.player.level();
   }

   private boolean inReach(Entity entity) {
      double range = this.player.entityInteractionRange() - 0.35;
      return entity.getBoundingBox().distanceToSqr(this.player.getEyePosition()) <= range * range && this.player.hasLineOfSight(entity);
   }

   /** Where to look on the NPC: its upper body. */
   private Vec3 vendorAimPoint() {
      return this.vendor.getBoundingBox().getCenter().add(0.0, this.vendor.getBbHeight() * 0.2, 0.0);
   }

   private void faceVendor(Minecraft mc) {
      if (!this.vendorPresent() || !this.inReach(this.vendor)) {
         this.phase = AutoFishClient.Phase.TO_VENDOR;
         this.resetWalkingPath();
         return;
      }
      Vec3 aimPoint = this.vendorAimPoint();
      Human.Look target = Human.lookAt(this.player.getEyePosition(), aimPoint);
      if (!Human.turnTo(this.look, target.yaw(), target.pitch())) {
         return;
      }
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      if (++this.openAttempts > MAX_OPEN_CLICKS) {
         this.stop(mc, Pinkfin.NAME + " did not open the menu. Selling stopped.");
         return;
      }
      InteractionResult result = mc.gameMode.interact(this.player, this.vendor, new EntityHitResult(this.vendor, aimPoint), InteractionHand.MAIN_HAND);
      if (result.consumesAction()) {
         this.player.swing(InteractionHand.MAIN_HAND);
      }
      this.phase = AutoFishClient.Phase.OPEN_VENDOR;
      this.menuWait = MENU_WAIT_TICKS;
      this.vendorRootScreen = null;
      this.settling = false;
   }

   /**
    * True once a condition has held for a short, human pause. Starts the pause the first time
    * the condition is seen.
    */
   private boolean settled(int min, int max) {
      if (!this.settling) {
         this.settling = true;
         this.delay = Human.reaction(min, max);
         return false;
      }
      return --this.delay <= 0;
   }

   private void checkVendorMenu(Minecraft mc) {
      if (mc.gui.screen() == null && MENU_WAIT_TICKS - this.menuWait >= RECLICK_TICKS && this.openAttempts < MAX_OPEN_CLICKS
         && this.vendorPresent() && this.inReach(this.vendor)) {
         // No menu yet: the click was ignored (it happens). Click him again straight away.
         this.phase = AutoFishClient.Phase.FACE_VENDOR;
         this.delay = 0;
         return;
      }
      if (--this.menuWait <= 0) {
         if (mc.gui.screen() == null && this.openAttempts < MAX_OPEN_CLICKS) {
            this.phase = AutoFishClient.Phase.FACE_VENDOR;
            this.delay = Human.reaction(10, 20);
         } else {
            this.stop(mc, "Opened " + Pinkfin.NAME + " but could not find a Sell button. Selling stopped.");
         }
         return;
      }
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      if (screen == null || !screen.getMenu().getCarried().isEmpty()) {
         return;
      }
      VendorMenu menu = this.describe(screen);
      if (!menu.loaded() || !this.settled(6, 12)) {
         return;
      }
      Slot sell = menu.sellButton();
      if (sell != null) {
         this.vendorRootScreen = screen;
         this.vendorRootPage = menu.fingerprint();
         this.clickVendorSlot(mc, screen, sell.index);
         this.phase = AutoFishClient.Phase.OPEN_FISH_MENU;
         this.menuWait = MENU_WAIT_TICKS;
         this.settling = false;
      } else if (menu.hasDepositSpace(Set.of()) && menu.confirmButton() != null) {
         // Already the page that takes the fish.
         this.beginDeposits();
      } else {
         this.settling = false;
      }
   }

   private void checkFishMenu(Minecraft mc) {
      if (--this.menuWait <= 0) {
         this.stop(mc, "The fish selling menu did not open. Selling stopped.");
         return;
      }
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      if (this.menuClosed(mc, screen)) {
         return;
      }
      if (screen == null || !screen.getMenu().getCarried().isEmpty()) {
         return;
      }
      VendorMenu menu = this.describe(screen);
      boolean newPage = screen != this.vendorRootScreen || !menu.fingerprint().equals(this.vendorRootPage);
      if (newPage && menu.loaded() && this.settled(6, 12)) {
         this.beginDeposits();
      }
   }

   private void beginDeposits() {
      this.fishBeforeSale = this.countFish(false);
      this.depositSource = -1;
      this.depositTarget = -1;
      this.depositStack = ItemStack.EMPTY;
      this.depositPlaced = false;
      this.quickMoveFailed = false;
      this.depositFailures = 0;
      this.depositMoves = 0;
      this.depositRefusals = 0;
      this.depositPlacedAny = false;
      this.menuClosedTicks = 0;
      this.confirmClicks = 0;
      this.refusedSlots.clear();
      this.skippedFish.clear();
      this.settling = false;
      this.phase = AutoFishClient.Phase.DEPOSIT_FISH;
      this.delay = Human.reaction(4, 9);
   }

   /**
    * Moves the fish into the vendor's menu one stack at a time: shift-click first, the way
    * players do, and if the menu ignores that, pick the fish up and put it in an empty slot.
    */
   private void depositFish(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      if (screen == null) {
         this.menuClosed(mc, null);
         return;
      }
      this.menuClosedTicks = 0;
      VendorMenu menu = this.describe(screen);
      ItemStack carried = screen.getMenu().getCarried();
      int inventoryFish = this.countFish(false);
      if (this.depositSource < 0 && !carried.isEmpty()) {
         // Left on the cursor by a skipped stack: put it back first.
         this.putBackCarried(mc, screen);
         this.delay = Human.reaction(4, 8);
         return;
      }

      if (this.depositSource >= 0) {
         if (!carried.isEmpty()) {
            if (!ItemStack.isSameItemSameComponents(carried, this.depositStack)) {
               this.stop(mc, "Something unexpected is on your cursor. Selling paused.");
               return;
            }
            if (this.depositPlaced) {
               // Still holding the fish after putting it down: that slot does not take fish.
               this.refusedSlots.add(this.depositTarget);
               this.depositFailures++;
               if (++this.depositRefusals >= (this.depositPlacedAny ? 2 : 4) && this.depositFailures < MAX_DEPOSIT_FAILURES) {
                  // Several empty slots refused this stack (two, once a slot is known to take fish): the
                  // menu does not buy it. Leave it and go on with the rest.
                  this.putBackCarried(mc, screen);
                  this.skippedFish.add(this.depositSource);
                  this.depositSource = -1;
                  this.depositPlaced = false;
                  this.depositRefusals = 0;
                  this.delay = Human.reaction(6, 10);
                  return;
               }
            }
            Slot target = menu.depositSlot(carried, this.refusedSlots);
            if (target == null || this.depositFailures >= MAX_DEPOSIT_FAILURES) {
               this.putBackCarried(mc, screen);
               this.depositSource = -1;
               this.phase = AutoFishClient.Phase.COMMIT_DEPOSIT;
               this.delay = Human.reaction(6, 10);
               return;
            }
            this.clickVendorSlot(mc, screen, target.index);
            this.depositTarget = target.index;
            this.depositPlaced = true;
            this.delay = Human.reaction(6, 10);
            return;
         }

         boolean moved = inventoryFish < this.depositInventoryBefore;
         if (moved) {
            this.depositFailures = 0;
            this.depositPlacedAny |= this.depositPlaced;
         } else if (!this.quickMoveFailed && !this.depositPlaced) {
            // Shift-click did nothing here; pick the fish up instead from now on.
            this.quickMoveFailed = true;
         } else {
            this.skippedFish.add(this.depositSource);
            this.depositFailures++;
         }
         this.depositSource = -1;
      }

      if (this.depositFailures >= MAX_DEPOSIT_FAILURES || this.depositMoves > 80) {
         if (menu.fishInMenu() > 0) {
            this.phase = AutoFishClient.Phase.COMMIT_DEPOSIT;
            this.delay = Human.reaction(6, 10);
         } else if (!this.endTripIfSold()) {
            this.stop(mc, Pinkfin.NAME + "'s menu would not take the fish. Selling stopped.");
         }
         return;
      }

      Slot fish = menu.nextFish(this.skippedFish);
      if (fish == null || !menu.hasDepositSpace(this.refusedSlots)) {
         this.phase = AutoFishClient.Phase.COMMIT_DEPOSIT;
         this.delay = Human.reaction(8, 14);
         return;
      }
      this.depositSource = fish.index;
      this.depositStack = fish.getItem().copy();
      this.depositInventoryBefore = inventoryFish;
      this.depositPlaced = false;
      this.depositRefusals = 0;
      this.depositMoves++;
      ContainerInput input = this.quickMoveFailed ? ContainerInput.PICKUP : ContainerInput.QUICK_MOVE;
      mc.gameMode.handleContainerInput(screen.getMenu().containerId, fish.index, 0, input, this.player);
      this.delay = this.quickMoveFailed ? Human.reaction(4, 7) : Human.reaction(7, 11);
   }

   /** Puts a fish held on the cursor back into the player's inventory. */
   private void putBackCarried(Minecraft mc, AbstractContainerScreen<?> screen) {
      AbstractContainerMenu menu = screen.getMenu();
      ItemStack carried = menu.getCarried();
      if (carried.isEmpty()) {
         return;
      }
      Slot back = this.depositSource >= 0 && this.depositSource < menu.slots.size() ? menu.getSlot(this.depositSource) : null;
      if (back == null || back.hasItem() || back.container != this.player.getInventory()) {
         back = null;
         for (Slot slot : menu.slots) {
            int index = slot.getContainerSlot();
            if (slot.container == this.player.getInventory() && index >= 0 && index < 36 && !slot.hasItem() && slot.mayPlace(carried)) {
               back = slot;
               break;
            }
         }
      }
      if (back != null) {
         this.clickVendorSlot(mc, screen, back.index);
      }
   }

   /**
    * This round sold nothing, but earlier rounds of the trip did (what is left the menu does not
    * buy): end the trip the normal way, back to fishing. False when nothing was sold at all.
    */
   private boolean endTripIfSold() {
      if (this.countFish(false) >= this.fishBeforeTrip) {
         return false;
      }
      this.player.closeContainer();
      this.saleRounds = MAX_SALE_ROUNDS;
      this.waitForSale();
      return true;
   }

   /**
    * The selling menu has closed while it should be open (the Fishing Math Game came up over it,
    * or the server closed it): after a moment, open the vendor again. True while waiting or done.
    */
   private boolean menuClosed(Minecraft mc, AbstractContainerScreen<?> screen) {
      if (screen != null || mc.gui.screen() != null) {
         this.menuClosedTicks = 0;
         return false;
      }
      if (++this.menuClosedTicks < 40) {
         return true;
      }
      this.menuClosedTicks = 0;
      if (++this.menuReopens <= MAX_MENU_REOPENS && this.vendorPresent()) {
         this.openAttempts = 0;
         this.phase = AutoFishClient.Phase.FACE_VENDOR;
         this.delay = Human.reaction(8, 16);
         message(mc, "The selling menu closed. Opening it again.");
      } else {
         this.stop(mc, "The selling menu closed before all the fish were in.");
      }
      return true;
   }

   private void commitDeposit(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      if (screen == null) {
         this.waitForSale();
         return;
      }
      if (!screen.getMenu().getCarried().isEmpty()) {
         this.putBackCarried(mc, screen);
         this.delay = Human.reaction(6, 10);
         return;
      }
      VendorMenu menu = this.describe(screen);
      if (menu.fishInMenu() == 0) {
         if (this.countFish(false) < this.fishBeforeSale) {
            // The fish were sold as they went in.
            this.waitForSale();
         } else if (!this.endTripIfSold()) {
            this.stop(mc, Pinkfin.NAME + "'s menu did not take any fish. Selling stopped.");
         }
         return;
      }
      Slot confirm = menu.confirmButton();
      if (confirm != null) {
         this.clickVendorSlot(mc, screen, confirm.index);
         this.confirmClicks++;
      } else {
         this.player.closeContainer();
      }
      this.waitForSale();
   }

   private void waitForSale() {
      this.phase = AutoFishClient.Phase.WAIT_FOR_SALE;
      this.delay = Human.reaction(16, 24);
   }

   private void finishSale(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      int left = this.countFish(false);
      AbstractContainerScreen<?> screen = this.vendorScreen(mc);
      if (screen != null) {
         if (!screen.getMenu().getCarried().isEmpty()) {
            this.stop(mc, "Selling paused. Check the menu and your cursor.");
            return;
         }
         VendorMenu menu = this.describe(screen);
         if (menu.fishInMenu() > 0) {
            // A second "are you sure" page, or the first click did not go through yet.
            Slot confirm = menu.confirmButton();
            if (confirm != null && this.confirmClicks < 3) {
               this.clickVendorSlot(mc, screen, confirm.index);
               this.confirmClicks++;
               this.delay = Human.reaction(16, 24);
            } else {
               this.stop(mc, "The fish are still in " + Pinkfin.NAME + "'s menu. Selling stopped.");
            }
            return;
         }
         if (left > 0 && left < this.fishBeforeSale && ++this.saleRounds < MAX_SALE_ROUNDS && menu.hasDepositSpace(Set.of())) {
            // Sold, and the same page takes more: sell the rest.
            this.beginDeposits();
            return;
         }
         this.player.closeContainer();
         this.delay = Human.reaction(6, 12);
         return;
      }

      if (left >= this.fishBeforeTrip) {
         this.stop(mc, "No fish were sold. Check " + Pinkfin.NAME + "'s menu.");
         return;
      }
      if (left > 0 && left < this.fishBeforeSale && ++this.saleRounds < MAX_SALE_ROUNDS) {
         this.openAttempts = 0;
         this.phase = AutoFishClient.Phase.FACE_VENDOR;
         this.delay = Human.reaction(8, 16);
         return;
      }
      int sold = this.fishBeforeTrip - left;
      this.vendor = null;
      this.vendorRootScreen = null;
      CloudBridge.onSaleFinished(sold);
      if (this.resumeFishing) {
         this.headBack(mc, "Sold " + sold + " fish.");
      } else {
         this.stop(mc, "Sold " + sold + " fish.");
      }
   }

   /** After a sale (or a trip called off from the dashboard): back to the fishing spot, or into the water on the void island. */
   private void headBack(Minecraft mc, String done) {
      if (this.sellFromWater && this.onVoidIsland(mc) && this.waterEntrySpot != null && this.waterEntryLevel == mc.level) {
         // Back to the edge where we went in, and in again.
         this.returnIntoWater = true;
         this.fishingSpot = this.waterEntrySpot.feet();
         this.fishingYaw = this.waterEntrySpot.yaw();
         this.fishingPitch = 20.0F;
         this.backAtSpot = false;
         this.phase = AutoFishClient.Phase.RETURN;
         this.resetWalkingPath();
         this.pathLegs = 0;
         this.delay = Human.reaction(8, 18);
         message(mc, done + " Walking back into the water.");
      } else if (this.sellFromWater && this.onVoidIsland(mc)) {
         this.waterBySearch(mc);
         message(mc, done + " Looking for a way back into the water.");
      } else {
         this.backAtSpot = false;
         this.phase = AutoFishClient.Phase.RETURN;
         this.resetWalkingPath();
         this.pathLegs = 0;
         this.delay = Human.reaction(8, 18);
         message(mc, done + " Walking back to your fishing spot.");
      }
   }

   private void walkBack(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      if (this.player.isInWater()) {
         if (this.returnIntoWater) {
            // Slipped in on the way: that is where we were going anyway.
            this.startWaterFishing(mc, this.fishingYaw, "In the water. Fishing here.");
         } else if (++this.shoreSlips > 2) {
            this.stop(mc, "Stopped on the way back: you kept ending up in the water. Walk to the shore and press F8.");
         } else {
            // An island fished from the shore: get back onto it and walk to a fishing spot again.
            this.beginShoreSearch(mc, false);
            this.arrivalChecked = true;
            this.commandTeleported = false;
            this.delay = 5;
            message(mc, "Ended up in the water on the way back. Getting back onto the island.");
         }
         return;
      }
      Vec3 offset = this.fishingSpot.subtract(this.player.position());
      boolean close = Math.abs(offset.y) < 1.0
         && (offset.horizontalDistance() <= 0.35 || this.walkingPath.isEmpty() && this.walkingGoal != null && offset.horizontalDistance() <= 0.6);
      if (this.backAtSpot || close) {
         // Once there, stay there and just turn back to the water.
         this.backAtSpot = true;
         this.resetWalkingPath();
         if (this.returnIntoWater) {
            this.returnIntoWater = false;
            this.islandFishingSpot = this.waterEntrySpot != null ? this.waterEntrySpot : new ShoreSpotFinder.Spot(this.fishingSpot, this.fishingYaw, ShoreSpotFinder.WATER_PITCH);
            this.startEnteringWater(mc);
            return;
         }
         if (Human.turnTo(this.look, this.fishingYaw, this.fishingPitch) && this.player.onGround()) {
            this.phase = AutoFishClient.Phase.FISH;
            this.delay = Human.reaction(10, 20);
            this.dryTicks = 0;
         }
         return;
      }
      if (this.walkingPath.isEmpty()) {
         if (!this.planLeg(mc, this.fishingSpot, 0.75)) {
            if (this.returnIntoWater) {
               this.waterBySearch(mc);
            } else {
               this.stop(mc, "Could not find the way back to your fishing spot.");
            }
            return;
         }
         if (this.walkingPath.isEmpty()) {
            // Still working out the way.
            return;
         }
         Vec3 end = this.walkingPath.getLast();
         if (end.subtract(this.fishingSpot).horizontalDistance() <= 0.8 && Math.abs(end.y - this.fishingSpot.y) < 0.1) {
            List<Vec3> exact = new java.util.ArrayList<>(this.walkingPath);
            exact.add(this.fishingSpot);
            this.walkingPath = exact;
         }
         return;
      }
      this.followPath(mc);
   }

   /** Back into the water on the void island by searching for a way in from here (with /fishing if need be). */
   private void waterBySearch(Minecraft mc) {
      this.returnIntoWater = false;
      this.beginShoreSearch(mc, false);
      this.arrivalChecked = true;
      // This walk gets its own /fishing if no way in is found from here.
      this.fishingCommands = 0;
      this.delay = Human.reaction(8, 18);
   }

   private void clickVendorSlot(Minecraft mc, AbstractContainerScreen<?> screen, int slot) {
      mc.gameMode.handleContainerInput(screen.getMenu().containerId, slot, 0, ContainerInput.PICKUP, this.player);
   }

   private AbstractContainerScreen<?> vendorScreen(Minecraft mc) {
      return mc.gui.screen() instanceof AbstractContainerScreen<?> screen && screen.getMenu() == this.player.containerMenu ? screen : null;
   }

   /** Whether this open menu reads as the vendor's: its Sell button, or the page that takes the fish. */
   private boolean looksLikeVendor(AbstractContainerScreen<?> screen) {
      VendorMenu menu = this.describe(screen);
      return menu.loaded() && (menu.sellButton() != null || menu.confirmButton() != null && menu.hasDepositSpace(Set.of()));
   }

   private VendorMenu describe(AbstractContainerScreen<?> screen) {
      return new VendorMenu(screen.getTitle().getString(), screen.getMenu(), this.player.getInventory());
   }

   // ---------------------------------------------------------------- Walking

   /**
    * Starts looking for a fishing spot after the server moved the player: to another island
    * ({@code newIsland}) or somewhere on this one (for example back to spawn).
    */
   /** Where the server put the player on this island (players arrive there), and the quiet spot chosen on it. */
   private Vec3 islandLanding;
   private Object landingLevel;
   private Vec3 quietSpot;
   private Object quietLevel;

   private void noteLanding(Minecraft mc) {
      if (this.player != null) {
         this.islandLanding = this.player.position();
         this.landingLevel = mc.level;
      }
   }

   private void beginShoreSearch(Minecraft mc, boolean newIsland) {
      this.endMultiplierRound(mc);
      this.endTrash();
      this.phase = AutoFishClient.Phase.FIND_SHORE;
      this.delay = ARRIVAL_SETTLE_TICKS;
      this.shoreSearchTicks = 0;
      this.shoreSearch = null;
      this.arrivalChecked = false;
      this.commandWait = 0;
      long now = System.nanoTime();
      // Moved by our own /fishing: that is where it takes us, so it is not sent again for this arrival.
      this.commandTeleported = now - this.lastFishingCommandAt < OWN_COMMAND_NANOS;
      if (now - this.lastFishingCommandAt > TimeUnit.SECONDS.toNanos(60L)) {
         this.fishingCommands = 0;
         this.recoveryStep = 0;
      }
      this.pinkfinWaitTicks = 0;
      this.pinkfinMissingTicks = 0;
      this.shoreApproaches = 0;
      this.shoreWaterTicks = 0;
      this.waterGuessed = false;
      this.spawnCommandTried = false;
      this.waterFishing = false;
      this.enteringWater = false;
      this.returnIntoWater = false;
      this.sellFromWater = false;
      this.leavingWater = false;
      this.islandFishingSpot = null;
      this.reeledBobber = null;
      this.splashedBobber = null;
      this.vendor = null;
      this.vendorRootScreen = null;
      this.walk = false;
      this.jump = false;
      this.sneak = false;
      this.frenzyStep = -1;
      this.frenzyActive = false;
      this.resetWalkingPath();
      message(mc, (newIsland ? "Island changed. Checking where you landed." : "Moved by the server. Looking for a fishing spot.")
         + (this.onVoidIsland(mc) ? " (Void island: fishing in the water.)" : ""));
   }

   /**
    * Why the player seems not to be at the island's fishing area, or null if they seem to be.
    * Captain Pinkfin is always in sight on the fishing island, so without him this is somewhere
    * else (spawn, usually). With him in sight but at the world's spawn point, /fishing is tried
    * once: wherever that leaves us is taken as the fishing area.
    */
   private String notAtFishingArea(Minecraft mc) {
      boolean atSpawn = false;
      var spawn = mc.level.getRespawnData();
      if (spawn != null && spawn.dimension() == mc.level.dimension()) {
         BlockPos pos = spawn.pos();
         double dx = pos.getX() + 0.5 - this.player.getX();
         double dz = pos.getZ() + 0.5 - this.player.getZ();
         atSpawn = dx * dx + dz * dz <= SPAWN_RADIUS * SPAWN_RADIUS;
      }
      if (Pinkfin.find(mc.level, this.player) == null) {
         return atSpawn ? "you are at spawn" : Pinkfin.NAME + " is not in sight";
      }
      return atSpawn && !this.commandTeleported && !this.spawnCommandTried ? "you are at spawn" : null;
   }

   /**
    * Not on the fishing island (say, kicked back to spawn): /fishing takes us there. If that does
    * not help, /spawn and then /fishing again, a few times over.
    */
   private void recoverIsland(Minecraft mc, String why) {
      if (this.recoveryStep > 2 * MAX_RECOVERIES) {
         this.recoveryStep = 0;
         this.stop(mc, "Could not get to the fishing island (" + why + ") with /fishing and /spawn. Go there and press F8.");
         return;
      }
      // Steps: /fishing, then /spawn and /fishing in turns.
      boolean spawn = this.recoveryStep % 2 == 1;
      boolean first = this.recoveryStep == 0;
      this.recoveryStep++;
      this.spawnCommandTried = true;
      // Counts as our own command, so the trip keeps what island it is heading to.
      this.lastFishingCommandAt = System.nanoTime();
      this.commandWait = FISHING_COMMAND_WAIT;
      this.commandFrom = this.player.position();
      this.shoreSearch = null;
      this.player.connection.sendCommand(spawn ? "spawn" : "fishing");
      message(mc, first ? "Not on the fishing island (" + why + "). Sent /fishing."
         : spawn ? "Still not on the fishing island (" + why + "). Sent /spawn, then /fishing again."
         : "Sent /fishing from spawn.");
   }

   private void sendFishingCommand(Minecraft mc, String why) {
      this.sendFishingCommandSaying(mc, "Not at the fishing area (" + why + "). Sent /fishing.");
   }

   private void sendFishingCommandSaying(Minecraft mc, String text) {
      this.fishingCommands++;
      this.lastFishingCommandAt = System.nanoTime();
      this.commandWait = FISHING_COMMAND_WAIT;
      this.commandFrom = this.player.position();
      this.shoreSearch = null;
      this.player.connection.sendCommand("fishing");
      message(mc, text);
   }

   private double walkLength(List<Vec3> path) {
      double length = 0.0;
      Vec3 last = this.player.position();
      for (Vec3 point : path) {
         length += point.distanceTo(last);
         last = point;
      }
      return length;
   }

   private boolean chunksLoaded(Minecraft mc) {
      int cx = this.player.blockPosition().getX() >> 4;
      int cz = this.player.blockPosition().getZ() >> 4;
      for (int x = cx - 2; x <= cx + 2; x++) {
         for (int z = cz - 2; z <= cz + 2; z++) {
            if (!mc.level.hasChunk(x, z)) {
               return false;
            }
         }
      }
      return true;
   }

   private void steerAlongPath(Minecraft mc) {
      Vec3 target = this.walkingPath.get(this.walkingStep);
      Vec3 position = this.player.position();
      Vec3 toTarget = target.subtract(position);
      if (this.walkingProgress.stalled(this.walkingStep, toTarget.length())) {
         if (++this.replans > 2) {
            this.stop(mc, "Walking stopped. A path obstacle could not be cleared.");
         } else {
            this.walkingPath = List.of();
            this.walkingProgress.reset();
         }
         return;
      }

      boolean last = this.walkingStep == this.walkingPath.size() - 1;
      boolean finalApproach = last && toTarget.horizontalDistance() < 1.0
         && (this.phase == AutoFishClient.Phase.TO_SHORE || this.phase == AutoFishClient.Phase.RETURN);
      if (finalApproach) {
         // Exact steering for the last step onto a fishing spot at the water's edge: the cast is
         // planned from that exact spot, so stopping short can leave no water in reach.
         // (The F7 miner steers the same way, in CoalMiner.)
         float wanted = (float)Math.toDegrees(Math.atan2(-toTarget.x, toTarget.z));
         float error = Mth.wrapDegrees(wanted - this.player.getYRot());
         this.player.setYRot(this.player.getYRot() + turnStep(error));
         Vec3 next = this.walkingStep + 1 < this.walkingPath.size() ? this.walkingPath.get(this.walkingStep + 1) : null;
         this.walkingInput = PathSteering.movement(position, this.player.getDeltaMovement(), target, next, this.player.getYRot());
         this.walk = this.walkingInput.lengthSquared() > 1.0E-4F;
         this.jump = this.walk && this.player.onGround() && toTarget.y > 0.61;
         return;
      }

      boolean canSprint = this.player.getFoodData().getFoodLevel() > 6 && !this.player.isInWater() && !this.player.isUsingItem();
      Human.Keys keys = this.human.walk(position, this.player.onGround(), this.player.getYRot(), this.walkingPath, this.walkingStep, canSprint, this.look);
      if (keys.arrived() && this.phase != AutoFishClient.Phase.TO_SHORE && this.phase != AutoFishClient.Phase.RETURN) {
         this.walkingStep = this.walkingPath.size();
         this.walkingInput = Vec2.ZERO;
         return;
      }
      this.walkingInput = keys.moveVector();
      this.walk = keys.forward() || keys.jump();
      this.jump = keys.jump();
      this.sprint = keys.sprint();
   }

   public static boolean shouldSprint() {
      return SESSION.sprint && SESSION.walk;
   }

   public static boolean shouldWalk(Input keys) {
      if (SESSION.phase != AutoFishClient.Phase.TO_VENDOR
         && SESSION.phase != AutoFishClient.Phase.RETURN
         && SESSION.phase != AutoFishClient.Phase.FIND_SHORE
         && SESSION.phase != AutoFishClient.Phase.TO_SHORE
         && SESSION.phase != AutoFishClient.Phase.ENTER_WATER
         && SESSION.phase != AutoFishClient.Phase.MINE_COAL) {
         return false;
      }
      Minecraft mc = Minecraft.getInstance();
      if (!hasActiveSession(mc) || mc.gui.screen() != null) {
         return false;
      } else if (!keys.forward() && !keys.backward() && !keys.left() && !keys.right() && !keys.jump() && !keys.shift()) {
         return SESSION.walk;
      } else {
         SESSION.stopForGood(mc, "Automatic walking cancelled by movement. Press F8 to resume.");
         return false;
      }
   }

   private void resetWalkingPath() {
      this.walkingPath = List.of();
      this.walkingGoal = null;
      this.walkingStep = 0;
      this.walkingProgress.reset();
      this.replans = 0;
      this.legSearch = null;
   }

   /** A stop that was not the player's doing: the mod starts again by itself after a short wait. */
   private void stop(Minecraft mc, String text) {
      this.stop(mc, text, true);
   }

   /** A stop the player asked for, or one that starting again cannot help: it stays off. */
   private void stopForGood(Minecraft mc, String text) {
      this.stop(mc, text, false);
   }

   private void stop(Minecraft mc, String text, boolean tryAgain) {
      boolean fishing = this.phase != AutoFishClient.Phase.OFF && this.phase != AutoFishClient.Phase.MINE_COAL;
      if (tryAgain && fishing && this.session && this.retries < MAX_RETRIES) {
         int wait = RETRY_WAIT_SECONDS[Math.min(this.retries, RETRY_WAIT_SECONDS.length - 1)];
         this.retryAt = this.clock + wait * 20L;
         text = text + " >> Starting again by itself in " + (wait >= 120 ? wait / 60 + " min" : wait + " s") + " (F8 switches it off).";
      } else {
         if (tryAgain && fishing && this.session) {
            text = text + " >> Gave up after " + MAX_RETRIES + " tries.";
         }
         this.session = false;
         this.retryAt = 0L;
         this.retries = 0;
         this.breakUntil = 0L;
      }
      this.screenWaitTicks = 0;
      this.resetCoalMining(mc);
      this.recoveryStep = 0;
      this.phase = AutoFishClient.Phase.OFF;
      this.walk = false;
      this.sprint = false;
      this.serverTransferDeadline = 0L;
      this.islandFishingSpot = null;
      this.vendor = null;
      this.vendorRootScreen = null;
      this.settling = false;
      this.sneak = false;
      this.frenzyStep = -1;
      this.frenzyActive = false;
      this.frenzyReady = false;
      this.endMultiplierRound(mc);
      this.endTrash();
      this.waterFishing = false;
      this.waterEntryFailures = 0;
      this.enteringWater = false;
      this.returnIntoWater = false;
      this.sellFromWater = false;
      this.leavingWater = false;
      this.legSearch = null;
      this.shoreSearch = null;
      message(mc, text);
      CloudBridge.onStopped(text, fishing, this.retryAt != 0L);
   }

   private void toggleCoalMining(Minecraft var1) {
      if (this.phase == AutoFishClient.Phase.MINE_COAL) {
         this.stop(var1, "Coal mining off.");
      } else if (!CoalMinePlanner.hasPickaxe(this.player.getMainHandItem())) {
         message(var1, "Equip a pickaxe to start coal mining.");
      } else {
         this.stopForGood(var1, "Coal mining on. Press F7 or move manually to stop.");
         this.phase = AutoFishClient.Phase.MINE_COAL;
         this.delay = 0;
         // The miner keeps its own route; the fishing phases' walking state is cleared, as the
         // miner's first target used to do when it shared it.
         this.resetWalkingPath();
         this.miner.start();
      }
   }

   private void mineCoal(Minecraft mc) {
      if (!CoalMinePlanner.hasPickaxe(this.player.getMainHandItem())) {
         this.stop(mc, "Mining stopped. Equip a pickaxe and press F7.");
         return;
      }
      if (this.player.isUsingItem()) {
         this.stopCoalBreak(mc);
         return;
      }
      this.miner.tick(this.gameMine, this.gameMine, this.gameMine);
   }

   private void resetCoalMining(Minecraft var1) {
      this.miner.reset(this.gameMine);
   }

   private void stopCoalBreak(Minecraft var1) {
      this.miner.stopBreak(this.gameMine);
   }

   /**
    * The server changed a block (ClientLevel.setServerVerifiedBlockState, or syncBlockState when it
    * corrects a predicted break): the F7 miner checks what depended on it.
    */
   public static void serverBlockChanged(BlockPos pos) {
      if (SESSION.phase == AutoFishClient.Phase.MINE_COAL) {
         SESSION.miner.blockChanged(pos);
      }
   }

   /** A chunk column was received (again) or unloaded (ClientLevel.onChunkLoaded / unload): the F7 miner reads its blocks near the player again. */
   public static void chunkChanged(int chunkX, int chunkZ) {
      if (SESSION.phase == AutoFishClient.Phase.MINE_COAL) {
         SESSION.miner.chunkChanged(chunkX, chunkZ);
      }
   }

   public static boolean holdingCoalBreak() {
      Minecraft var0 = Minecraft.getInstance();
      return SESSION.miner.breaking()
         && SESSION.phase == AutoFishClient.Phase.MINE_COAL
         && hasActiveSession(var0)
         && var0.gui.screen() == null
         && var0.gui.overlay() == null;
   }

   /**
    * The game as the F7 miner sees it: the client level, the player and the game mode. Read fresh
    * on every call, so it is always the current world and player.
    */
   private final class GameMine implements MineWorld, MineBody, MineActions {
      private ClientLevel level() {
         return Minecraft.getInstance().level;
      }

      @Override
      public BlockGetter blocks() {
         return this.level();
      }

      @Override
      public boolean hasChunk(int chunkX, int chunkZ) {
         return this.level().hasChunk(chunkX, chunkZ);
      }

      @Override
      public long gameTime() {
         return this.level().getGameTime();
      }

      @Override
      public WalkPath.Ground ground() {
         return WalkPath.ground(this.level(), AutoFishClient.this.player);
      }

      @Override
      public Vec3 position() {
         return AutoFishClient.this.player.position();
      }

      @Override
      public Vec3 eyePosition() {
         return AutoFishClient.this.player.getEyePosition();
      }

      @Override
      public float eyeHeight() {
         return AutoFishClient.this.player.getEyeHeight();
      }

      @Override
      public float bbWidth() {
         return AutoFishClient.this.player.getBbWidth();
      }

      @Override
      public boolean onGround() {
         return AutoFishClient.this.player.onGround();
      }

      @Override
      public double reach() {
         return AutoFishClient.this.player.blockInteractionRange();
      }

      @Override
      public float yaw() {
         return AutoFishClient.this.player.getYRot();
      }

      @Override
      public float pitch() {
         return AutoFishClient.this.player.getXRot();
      }

      @Override
      public Vec3 velocity() {
         return AutoFishClient.this.player.getDeltaMovement();
      }

      @Override
      public Vec3 viewVector() {
         return AutoFishClient.this.player.getViewVector(1.0F);
      }

      @Override
      public CollisionContext collision() {
         return CollisionContext.of(AutoFishClient.this.player);
      }

      @Override
      public float destroyProgress(BlockState state, BlockPos pos) {
         LocalPlayer player = AutoFishClient.this.player;
         float progress = state.getDestroyProgress(player, this.level(), pos);
         // The game's figure is five times lower in the air; the miner only breaks on the ground.
         return player.onGround() ? progress : progress * 5.0F;
      }

      @Override
      public void steer(Vec2 input, boolean walk, boolean jump) {
         AutoFishClient.this.walkingInput = input;
         AutoFishClient.this.walk = walk;
         AutoFishClient.this.jump = jump;
      }

      @Override
      public void look(float yaw, float pitch) {
         AutoFishClient.this.player.setYRot(yaw);
         AutoFishClient.this.player.setXRot(pitch);
      }

      @Override
      public boolean startDestroy(BlockPos pos, Direction face) {
         return Minecraft.getInstance().gameMode.startDestroyBlock(pos, face);
      }

      @Override
      public boolean continueDestroy(BlockPos pos, Direction face) {
         return Minecraft.getInstance().gameMode.continueDestroyBlock(pos, face);
      }

      @Override
      public boolean destroying() {
         return Minecraft.getInstance().gameMode.isDestroying();
      }

      @Override
      public void stopDestroy() {
         MultiPlayerGameMode gameMode = Minecraft.getInstance().gameMode;
         if (gameMode != null) {
            gameMode.stopDestroyBlock();
         }
      }

      @Override
      public void swing(BlockPos pos, Direction face) {
         this.level().addBreakingBlockEffect(pos, face);
         AutoFishClient.this.player.swing(InteractionHand.MAIN_HAND);
      }
   }

   private InteractionHand rodHand() {
      for (InteractionHand var4 : InteractionHand.values()) {
         if (this.player.getItemInHand(var4).getItem() instanceof FishingRodItem) {
            return var4;
         }
      }

      return null;
   }

   private void reel(Minecraft var1, InteractionHand var2, FishingHook var3) {
      this.reeledBobber = var3;
      this.splashedBobber = null;
      this.useRod(var1, var2);
      // Cast again after a short, human pause instead of waiting two seconds.
      this.delay = this.frenzyActive
         ? Human.reaction(FRENZY_RECAST_MIN_TICKS, FRENZY_RECAST_MAX_TICKS)
         : Human.reaction(RECAST_MIN_TICKS, RECAST_MAX_TICKS);
      this.reelWaitTicks = 0;
   }

   private boolean hasRecentSplash(FishingHook var1) {
      return var1 == this.splashedBobber && var1.level().getGameTime() - this.splashTick <= 8L;
   }

   public static void onBobberSplash(double var0, double var2, double var4) {
      Minecraft var6 = Minecraft.getInstance();
      if (SESSION.phase == AutoFishClient.Phase.FISH && var6.player != null && var6.player == SESSION.player) {
         FishingHook var7 = var6.player.fishing;
         if (var7 != null && var7 != SESSION.reeledBobber && !var7.isRemoved()) {
            Vec3 var8 = new Vec3(var0, var2, var4);
            double var9 = var7.distanceToSqr(var8);
            if (!(var9 > 2.25)) {
               List var11 = var7.level()
                  .getEntitiesOfClass(FishingHook.class, var7.getBoundingBox().inflate(3.0), var4x -> var4x != var7 && var4x.distanceToSqr(var8) <= var9);
               if (var11.isEmpty()) {
                  SESSION.splashedBobber = var7;
                  SESSION.splashTick = var7.level().getGameTime();
               }
            }
         }
      }
   }

   private void useRod(Minecraft var1, InteractionHand var2) {
      // Never right-click while sneaking: sneak + right-click opens the rod upgrade menu.
      if (this.sneak || this.player.isShiftKeyDown()) {
         return;
      }
      if (var1.gameMode.useItem(this.player, var2).consumesAction()) {
         this.player.swing(var2);
      }
   }

   private String dimension() {
      return this.player.level().dimension().identifier().toString();
   }

   public static Slot highlightedMathGameAnswer(AbstractContainerMenu var0) {
      LocalPlayer var1 = Minecraft.getInstance().player;
      return var1 == null ? null : FishingMathGame.correctChoice(var0, var1.getInventory());
   }

   private int countFish(boolean var1) {
      int var2 = 0;

      for (ItemStack var4 : this.player.getInventory().getNonEquipmentItems()) {
         // Fish worth selling: junk (what goes into /trash) is never counted or sold.
         if (CatchFilter.isFish(var4) && (var1 ? CatchFilter.classify(var4) == CatchFilter.Decision.PROTECTED : CatchFilter.classify(var4) != CatchFilter.Decision.DROP)) {
            var2 += var4.getCount();
         }
      }

      return var2;
   }

   private void findShore(Minecraft mc) {
      if (++this.shoreSearchTicks > 20 * 60) {
         this.stop(mc, "Could not find a safe route to open water. Move to the shore and press F8.");
         return;
      }
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      if (this.commandWait > 0) {
         if (this.commandFrom != null && this.player.position().distanceToSqr(this.commandFrom) > 2.25) {
            // /fishing moved us (even a short way): let things settle, then check the new spot.
            this.commandWait = 0;
            this.arrivalChecked = false;
            this.commandTeleported = true;
            this.delay = 30;
            message(mc, "Teleported by /fishing. Checking whether you are next to the water.");
            return;
         }
         if (--this.commandWait > 0) {
            return;
         }
         // Not moved: look again (a second /fishing if still at spawn), then for water from here.
         this.arrivalChecked = false;
         this.commandTeleported = false;
         message(mc, "No teleport after /fishing.");
      }
      boolean inWater = this.player.isInWater();
      if (!inWater) {
         this.shoreWaterTicks = 0;
         if (!this.player.onGround()) {
            return;
         }
      }
      if (!this.arrivalChecked) {
         if (!this.chunksLoaded(mc)) {
            return;
         }
         // On the fishing island Captain Pinkfin is always in sight. Entities can show up a moment
         // after the chunks, so give him a few seconds before deciding he is not here.
         String why = this.notAtFishingArea(mc);
         if (why != null && ++this.pinkfinWaitTicks < PINKFIN_WAIT_TICKS) {
            return;
         }
         this.arrivalChecked = true;
         this.pinkfinWaitTicks = 0;
         if (why != null) {
            this.recoverIsland(mc, why);
            return;
         }
         this.recoveryStep = 0;
         // What kind of island is this? On the void island the fishing is done from inside the
         // water; on every other island from the shore.
         this.identifyIsland(mc, true);
         this.shoreSearch = null;
      }
      boolean voidHere = this.onVoidIsland(mc);
      if (inWater) {
         if (voidHere) {
            this.startWaterFishing(mc, this.player.getYRot(), "In the water. Fishing here.");
            return;
         }
         // In the water on an island that is fished from the shore. It may only be a splash on the
         // way; if not, /fishing puts the player back on dry land.
         if (++this.shoreWaterTicks < 40) {
            return;
         }
         if (!this.commandTeleported && this.fishingCommands < MAX_FISHING_COMMANDS) {
            this.sendFishingCommandSaying(mc, "In the water, and this island is fished from the shore. Sent /fishing to get back onto it.");
            return;
         }
         // /fishing did not help: look for a way to the shore from here.
      }
      if (this.shoreSearch == null) {
         // The search also finds the spot you are standing on, if that is the best one.
         // Every island but the void one: a quiet spot away from the landing and from other players.
         if (voidHere) {
            this.shoreSearch = ShoreSpotFinder.searchWaterEntry(mc.level, this.player);
         } else {
            // Quiet is measured from where players arrive on this island (not from wherever the
            // search starts), and the spot already chosen here is kept unless someone came near it.
            if (this.landingLevel != mc.level || this.islandLanding == null) {
               this.noteLanding(mc);
            }
            Vec3 previous = this.quietLevel == mc.level ? this.quietSpot : null;
            this.shoreSearch = ShoreSpotFinder.searchQuiet(mc.level, this.player, this.islandLanding, previous);
         }
         return;
      }
      if (!this.shoreSearch.step(SHORE_SEARCH_BUDGET)) {
         return;
      }
      ShoreSpotFinder.Plan plan = this.shoreSearch.result();
      this.shoreSearch = null;
      if (plan == null) {
         if (!this.waterGuessed && this.identifyIsland(mc, false)) {
            // The island's sign or water came into sight since: search again, for the other kind of spot.
            return;
         }
         // With no shore to cast from, walking into the water may be tried once: not on an island
         // with open water in sight (it is fished from the shore), and not from inside the water.
         boolean mayGuess = !voidHere && !this.waterGuessed && !inWater && !this.openWaterKnown(mc);
         if (mayGuess && this.waterHere != null && this.waterHere.mostlyCovered()) {
            // What water there is lies under a cover: the void.
            this.waterGuessed = true;
            this.promoteByTerrain(mc);
            message(mc, "No open water to cast into, and the water here is covered. Looking for a way into it.");
         } else if (this.fishingCommands < MAX_FISHING_COMMANDS) {
            this.sendFishingCommand(mc, voidHere ? "no way into the water nearby" : "no open water nearby");
         } else if (voidHere) {
            this.stop(mc, "Could not find a way into the water near here, even after /fishing. Walk into the water and press F8.");
         } else if (mayGuess) {
            // No open water in sight and nothing to cast into from any shore: the last thing to
            // try is that this is the void island, with its water below.
            this.waterGuessed = true;
            this.promoteByTerrain(mc);
            message(mc, "No open water to cast into from the shore. Looking for a way into the water.");
         } else {
            this.stop(mc, "Could not find a spot on the shore to fish from, even after /fishing. Walk to the shore and press F8.");
         }
         return;
      }
      this.resetWalkingPath();
      this.islandFishingSpot = plan.spot();
      if (!plan.intoWater()) {
         this.quietSpot = plan.spot().feet();
         this.quietLevel = mc.level;
      }
      this.enteringWater = plan.intoWater();
      this.walkingPath = plan.path();
      this.shoreWaterTicks = 0;
      this.phase = AutoFishClient.Phase.TO_SHORE;
      this.delay = Human.reaction(4, 10);
      double walk = this.walkLength(plan.path());
      if (this.enteringWater) {
         message(mc, walk < 1.5 ? "Walking into the water from here." : "Walking " + Math.round(walk) + " blocks to the edge, then into the water.");
      } else {
         message(mc, walk < 1.5 ? "Already next to the water. Fishing here." : "Walking to the water (" + Math.round(walk) + " blocks).");
      }
   }

   private void walkToShore(Minecraft mc) {
      if (this.delay > 0) {
         this.delay--;
         return;
      }
      if (this.player.isInWater()) {
         if (this.enteringWater) {
            // Slipped into the water on the way: that is where we wanted to be anyway.
            this.startWaterFishing(mc, this.islandFishingSpot.yaw(), "In the water. Fishing here.");
            return;
         }
         // Slipped into the water on the way to the shore. A step through a puddle is no trouble;
         // staying in it is: start again (which gets the player back onto dry land with /fishing).
         if (++this.shoreWaterTicks >= 40) {
            this.shoreWaterTicks = 0;
            if (++this.shoreSlips > 2) {
               this.stop(mc, "Kept ending up in the water on the way to the shore. Walk to the shore and press F8.");
            } else {
               this.beginShoreSearch(mc, false);
               this.arrivalChecked = true;
               this.commandTeleported = false;
               this.delay = 5;
               message(mc, "Ended up in the water on the way to the shore. Getting back onto the island.");
            }
            return;
         }
         // In the water for a moment: keep walking the route, but do not give up on it from in here
         // (no new route, no "stuck"); getting out, or the restart above, settles it.
         this.walkingProgress.hold();
         if (this.walkingPath.isEmpty()) {
            return;
         }
         this.walkingStep = WalkPath.advance(this.walkingPath, this.walkingStep, this.player.position(), this.player.onGround());
         if (this.walkingStep < this.walkingPath.size()) {
            this.steerAlongPath(mc);
         }
         return;
      } else if (this.shoreWaterTicks > 0) {
         // Out of the water again; a tick in and a tick out in turn must still add up to "in the water".
         this.shoreWaterTicks--;
      }
      if (this.walkingPath.isEmpty()) {
         // A new route (after getting stuck), worked out over a few ticks while standing still.
         if (this.legSearch == null) {
            this.legSearch = WalkPath.nearSearch(mc.level, this.player, this.islandFishingSpot.feet(), 0.5);
         }
         List<Vec3> path = this.legSearch.step(System.nanoTime() + LEG_SEARCH_NANOS);
         if (path == null) {
            return;
         }
         this.legSearch = null;
         if (path.isEmpty() || path.getLast().distanceTo(this.islandFishingSpot.feet()) > 0.75) {
            this.stop(mc, "Could not reach the selected fishing spot. Aim at the water and press F8.");
            return;
         }
         this.walkingPath = path;
         this.walkingStep = 0;
      }
      this.walkingStep = WalkPath.advance(this.walkingPath, this.walkingStep, this.player.position(), this.player.onGround());
      if (this.walkingStep < this.walkingPath.size()) {
         this.steerAlongPath(mc);
         return;
      }
      if (this.enteringWater) {
         // At the edge: turn to the water and walk off into it.
         this.startEnteringWater(mc);
         return;
      }
      ShoreSpotFinder.Spot spot = ShoreSpotFinder.aim(mc.level, this.player);
      if (spot == null && this.player.position().distanceTo(this.islandFishingSpot.feet()) > 0.6 && this.shoreApproaches < 3) {
         // Not quite on the planned spot: step onto it (a fresh route there) and look again.
         this.shoreApproaches++;
         this.walkingPath = List.of();
         this.walkingProgress.reset();
         return;
      }
      if (spot == null) {
         // Cast the way that was planned from the spot; the bobber check catches it if that is not water.
         spot = new ShoreSpotFinder.Spot(this.player.position(), this.islandFishingSpot.yaw(), this.islandFishingSpot.pitch());
      }
      if (this.aim(spot.yaw(), spot.pitch())) {
         this.islandFishingSpot = spot;
         this.phase = AutoFishClient.Phase.FISH;
         this.delay = 20;
         this.dryTicks = 0;
         this.shoreSlips = 0;
         message(mc, "Island fishing spot ready.");
      }
   }

   private boolean aim(float var1, float var2) {
      float var3 = Mth.wrapDegrees(var1 - this.player.getYRot());
      float var4 = var2 - this.player.getXRot();
      this.player.setYRot(this.player.getYRot() + turnStep(var3));
      this.player.setXRot(Mth.approach(this.player.getXRot(), var2, 6.0F));
      return Math.abs(var3) <= 1.0F && Math.abs(var4) <= 1.0F;
   }

   private static float turnStep(float var0) {
      return Math.abs(var0) <= 1.0F ? var0 : Mth.clamp(var0 * 0.35F, -14.0F, 14.0F);
   }

   public static boolean shouldJump() {
      return SESSION.jump;
   }

   public static Vec2 walkingInput() {
      return SESSION.walkingInput;
   }

   // ---------------------------------------------------------------- Control page

   /** Runs every tick, in a world or not: takes the page's commands and tells it what is going on. */
   private void panelTick(Minecraft mc) {
      this.panelClock++;
      boolean world = hasWorld(mc);
      if (world && mc.getCurrentServer() != null) {
         this.lastServer = mc.getCurrentServer();
      }
      if (world && !this.panelAnnounced) {
         this.panelAnnounced = true;
         this.announcePanel(mc);
      }

      boolean acted = false;
      for (ControlPanel.Command command = ControlPanel.poll(); command != null; command = ControlPanel.poll()) {
         this.panelCommand(mc, command);
         acted = true;
      }

      if (this.reconnectIn >= 0 && --this.reconnectIn < 0) {
         if (hasWorld(mc)) {
            ControlPanel.log("panel", "Still in the world: not reconnecting.");
         } else if (this.lastServer != null) {
            ControlPanel.log("panel", "Connecting to " + this.lastServer.ip + "…");
            ConnectScreen.startConnecting(new JoinMultiplayerScreen(new TitleScreen()), mc, ServerAddress.parseString(this.lastServer.ip), this.lastServer, false, null);
         }
      }

      boolean running = this.phase != AutoFishClient.Phase.OFF && hasWorld(mc);
      if (!running) {
         this.runningSince = 0L;
      } else if (this.runningSince == 0L) {
         this.runningSince = System.nanoTime();
      }
      if (acted || this.panelClock % 10L == 0L) {
         ControlPanel.status(this.panelStatus(mc));
      }
      this.panelScreen(mc);
   }

   /** Says once, in the chat, where the control page is. */
   private void announcePanel(Minecraft mc) {
      String url = ControlPanel.localUrl();
      if (url == null) {
         if (ControlPanel.problem() != null) {
            mc.gui.hud.getChat().addClientSystemMessage(Component.literal("[World Autofish] " + ControlPanel.problem()));
         }
         return;
      }
      Component link = Component.literal(url)
         .withStyle(style -> style.withColor(ChatFormatting.AQUA).withUnderlined(true).withClickEvent(new ClickEvent.OpenUrl(URI.create(url))));
      mc.gui.hud.getChat().addClientSystemMessage(Component.literal("[World Autofish] Control page: ").append(link));
   }

   private void panelCommand(Minecraft mc, ControlPanel.Command command) {
      boolean world = hasWorld(mc);
      switch (command.name()) {
         case "start" -> {
            ControlPanel.log("panel", "Start fishing.");
            this.panelStart = true;
         }
         case "stop" -> {
            ControlPanel.log("panel", "Stop.");
            this.panelStop = true;
         }
         case "sell" -> {
            boolean cancel = command.text().equals("cancel");
            ControlPanel.log("panel", cancel ? "Cancel selling." : "Sell fish.");
            this.panelSell = cancel ? 2 : 1;
         }
         case "mine" -> {
            boolean off = command.text().equals("off");
            ControlPanel.log("panel", off ? "Coal mining off." : "Coal mining on.");
            this.panelMine = off ? 2 : 1;
         }
         case "close" -> {
            if (!world || mc.gui.screen() == null) {
               ControlPanel.log("panel", "Close menu: no menu is open.");
            } else {
               ControlPanel.log("panel", "Closed the open menu.");
               if (mc.gui.screen() instanceof AbstractContainerScreen<?>) {
                  mc.player.closeContainer();
               } else {
                  mc.gui.setScreen(null);
               }
            }
         }
         case "chat" -> {
            String text = command.text();
            if (!world) {
               ControlPanel.log("panel", "Not sent, you are not in a world: " + text);
            } else if (text.isEmpty() || text.equals("/")) {
               ControlPanel.log("panel", "Nothing to send.");
            } else if (text.startsWith("/")) {
               ControlPanel.log("panel", "Sent command: " + text);
               mc.player.connection.sendCommand(text.substring(1));
            } else {
               ControlPanel.log("panel", "Sent chat: " + text);
               mc.player.connection.sendChat(text);
            }
         }
         case "disconnect" -> {
            this.reconnectIn = -1;
            if (!world) {
               ControlPanel.log("panel", "Disconnect: you are not in a world.");
            } else {
               ControlPanel.log("panel", "Disconnected from the server.");
               mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
            }
         }
         case "reconnect" -> {
            if (this.lastServer == null) {
               ControlPanel.log("panel", "Reconnect: no server yet. Join the server by hand once, then this button works.");
            } else if (mc.gui.screen() instanceof ConnectScreen) {
               ControlPanel.log("panel", "Reconnect: already connecting.");
            } else {
               if (world) {
                  ControlPanel.log("panel", "Reconnecting: leaving the server first.");
                  mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
               }
               this.reconnectIn = world ? 40 : 2;
            }
         }
         default -> {
         }
      }
   }

   /** The page's Start, Stop, Sell and mining presses, taken where the keys are. */
   private void panelPresses(Minecraft mc) {
      if (!this.panelStart && !this.panelStop && this.panelSell == 0 && this.panelMine == 0) {
         return;
      }
      boolean starting = this.panelStart || this.panelSell == 1 || this.panelMine == 1;
      if (starting && (mc.gui.screen() instanceof PauseScreen || mc.gui.screen() instanceof ChatScreen)) {
         // With the window in the background the game sits in its pause menu while the mod is off
         // (or in the chat, after clicking the page's link): nothing would move behind it.
         mc.gui.setScreen(null);
      }
      if (this.panelStop) {
         this.panelStop = false;
         if (this.phase != AutoFishClient.Phase.OFF || this.retryAt != 0L) {
            this.toggle(mc);
         } else {
            ControlPanel.log("panel", "Already off.");
         }
      }
      if (this.panelStart) {
         this.panelStart = false;
         if (this.phase != AutoFishClient.Phase.OFF) {
            ControlPanel.log("panel", "Already running.");
         } else if (this.retryAt != 0L) {
            // Waiting to start again by itself: start now instead.
            this.retryAt = this.clock;
         } else {
            if (this.rodHand() == null) {
               // Nobody is at the keyboard to pick the rod: take it from the hotbar.
               Inventory inventory = this.player.getInventory();
               for (int slot = 0; slot < 9; slot++) {
                  if (inventory.getItem(slot).getItem() instanceof FishingRodItem) {
                     inventory.setSelectedSlot(slot);
                     break;
                  }
               }
            }
            this.toggle(mc);
         }
      }
      if (this.panelMine != 0) {
         boolean on = this.panelMine == 1;
         this.panelMine = 0;
         if (on == (this.phase == AutoFishClient.Phase.MINE_COAL)) {
            ControlPanel.log("panel", on ? "Already mining." : "Not mining.");
         } else if (mc.gui.screen() == null) {
            this.toggleCoalMining(mc);
         } else {
            ControlPanel.log("panel", "Close the open menu first.");
         }
      }
      if (this.panelSell != 0) {
         boolean sell = this.panelSell == 1;
         this.panelSell = 0;
         if (sell == this.isSelling()) {
            ControlPanel.log("panel", sell ? "Already selling." : "Not selling.");
         } else if (mc.gui.screen() == null || this.isSelling()) {
            this.sellNow(mc);
         } else {
            ControlPanel.log("panel", "Close the open menu first.");
         }
      }
      // Straight away, so the page's buttons show the new state on its next look.
      ControlPanel.status(this.panelStatus(mc));
   }

   private void clearPanelPresses(String why) {
      if (this.panelStart || this.panelStop || this.panelSell != 0 || this.panelMine != 0) {
         ControlPanel.log("panel", why);
      }
      this.panelStart = false;
      this.panelStop = false;
      this.panelSell = 0;
      this.panelMine = 0;
   }

   /** Everything the page shows, as JSON. */
   private String panelStatus(Minecraft mc) {
      ControlPanel.Json json = new ControlPanel.Json();
      boolean world = hasWorld(mc);
      Screen screen = mc.gui.screen();
      json.put("version", FabricLoader.getInstance().getModContainer("world_autofish").map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse(""));
      json.put("connected", world);
      json.put("connecting", screen instanceof ConnectScreen || this.reconnectIn >= 0);
      json.put("server", this.lastServer == null ? null : this.lastServer.ip);
      json.put("canReconnect", this.lastServer != null);
      String title = screen == null ? null : screen instanceof TitleScreen ? "Title screen" : screen.getTitle().getString();
      json.put("screen", title != null && title.isBlank() ? screen.getClass().getSimpleName() : title);
      json.put("fps", mc.getFps());
      json.put("focused", mc.isWindowActive());
      json.put("message", this.lastMessage);
      json.put("messageAge", this.lastMessageAt == 0L ? -1L : (System.nanoTime() - this.lastMessageAt) / 1_000_000_000L);
      if (!world) {
         json.put("doing", screen instanceof DisconnectedScreen ? "Disconnected" : screen instanceof ConnectScreen ? "Connecting" : "Not in a world");
         return json.end();
      }

      LocalPlayer player = mc.player;
      boolean mine = player == this.player;
      json.put("player", player.getName().getString());
      json.put("phase", this.phase.name());
      json.put("doing", this.doing());
      // Waiting to start again by itself still counts as running: the page's button then stops it.
      json.put("running", this.phase != AutoFishClient.Phase.OFF || this.retryAt != 0L);
      json.put("retryIn", this.phase == AutoFishClient.Phase.OFF && this.retryAt != 0L ? Math.max(0L, (this.retryAt - this.clock) / 20L) : -1L);
      json.put("selling", this.isSelling());
      json.put("mining", this.phase == AutoFishClient.Phase.MINE_COAL);
      json.put("runningFor", this.runningSince == 0L ? -1L : (System.nanoTime() - this.runningSince) / 1_000_000_000L);
      json.put("x", player.getX());
      json.put("y", player.getY());
      json.put("z", player.getZ());
      json.put("health", (double)player.getHealth());
      json.put("maxHealth", (double)player.getMaxHealth());
      json.put("food", (long)player.getFoodData().getFoodLevel());
      json.put("inWater", player.isInWater());
      boolean rod = false;
      for (InteractionHand hand : InteractionHand.values()) {
         rod |= player.getItemInHand(hand).getItem() instanceof FishingRodItem;
      }
      json.put("rod", rod);
      json.put("casting", player.fishing != null);
      if (mine) {
         json.put("freeSlots", (long)this.freeSlots());
         json.put("fish", (long)this.countFish(false));
      }
      json.put("pinkfin", Pinkfin.find(mc.level, player) != null);
      json.put("voidIsland", this.onVoidIsland(mc));
      json.put("island", this.islandNameHere(mc));
      json.put("sellAt", (long)SELL_AT_FREE_SLOTS);
      json.put("frenzy", this.frenzyActive);
      return json.end();
   }

   /** What the mod is doing, in plain words. */
   private String doing() {
      return switch (this.phase) {
         case OFF -> this.breakUntil != 0L ? "On a break; fishing again in " + Math.max(1L, (this.breakUntil - System.currentTimeMillis()) / 60_000L) + " min"
            : this.retryAt != 0L ? "Stopped; starting again by itself in " + Math.max(0L, (this.retryAt - this.clock) / 20L) + " s" : "Off";
         case FISH -> this.frenzyActive ? "Fishing (Feeding Frenzy)" : this.waterFishing ? "Fishing in the water" : "Fishing";
         case MINE_COAL -> "Mining coal";
         case FIND_SHORE -> "Looking for the water";
         case TO_SHORE -> "Walking to the water";
         case TO_VENDOR -> "Walking to " + Pinkfin.NAME;
         case FACE_VENDOR, OPEN_VENDOR, OPEN_FISH_MENU, DEPOSIT_FISH, COMMIT_DEPOSIT, WAIT_FOR_SALE -> "Selling fish";
         case RETURN -> "Walking back to the fishing spot";
         case MULTIPLIER -> "Using multipliers";
         case TRASH -> "Putting junk in /trash";
         case CRATE -> "Chained crate";
         case ENTER_WATER -> "Walking into the water";
         case LEAVE_WATER -> "Leaving the water to sell";
      };
   }

   /** Takes a small picture of the screen for the page's live view, about once a second while a page is watching. */
   private void panelScreen(Minecraft mc) {
      long now = System.nanoTime();
      if (this.screenShotPending && now - this.screenShotAt > TimeUnit.SECONDS.toNanos(5L)) {
         this.screenShotPending = false;
      }
      if (this.screenShotPending || !ControlPanel.screenWanted() || now - this.screenShotAt < TimeUnit.MILLISECONDS.toNanos(900L)) {
         return;
      }
      this.screenShotAt = now;
      this.screenShotPending = true;
      try {
         Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
            try (image) {
               shrinkForPanel(image);
            } catch (Throwable t) {
               ControlPanel.screenFailed("The live view could not read the screen: " + t);
            } finally {
               this.screenShotPending = false;
            }
         });
      } catch (Throwable t) {
         this.screenShotPending = false;
         ControlPanel.screenFailed("The live view could not read the screen: " + t);
      }
   }

   /** Scales a screenshot down to at most 640 pixels wide and hands it to the page. */
   private static void shrinkForPanel(NativeImage image) {
      int fullWidth = image.getWidth();
      int fullHeight = image.getHeight();
      if (fullWidth < 2 || fullHeight < 2) {
         return;
      }
      int width = Math.min(640, fullWidth);
      int height = Math.max(1, (int)Math.round((double)fullHeight * width / fullWidth));
      int[] rgb = new int[width * height];
      for (int y = 0; y < height; y++) {
         // Two samples each way per pixel, averaged, so small text stays readable.
         int y0 = (int)((y + 0.25) * fullHeight / height);
         int y1 = Math.min(fullHeight - 1, (int)((y + 0.75) * fullHeight / height));
         for (int x = 0; x < width; x++) {
            int x0 = (int)((x + 0.25) * fullWidth / width);
            int x1 = Math.min(fullWidth - 1, (int)((x + 0.75) * fullWidth / width));
            int a = image.getPixel(x0, y0);
            int b = image.getPixel(x1, y0);
            int c = image.getPixel(x0, y1);
            int d = image.getPixel(x1, y1);
            int red = (a >> 16 & 0xFF) + (b >> 16 & 0xFF) + (c >> 16 & 0xFF) + (d >> 16 & 0xFF) >> 2;
            int green = (a >> 8 & 0xFF) + (b >> 8 & 0xFF) + (c >> 8 & 0xFF) + (d >> 8 & 0xFF) >> 2;
            int blue = (a & 0xFF) + (b & 0xFF) + (c & 0xFF) + (d & 0xFF) >> 2;
            rgb[y * width + x] = red << 16 | green << 8 | blue;
         }
      }
      ControlPanel.offerScreen(width, height, rgb);
   }

   private static void message(Minecraft mc, String text) {
      SESSION.lastMessage = text;
      SESSION.lastMessageAt = System.nanoTime();
      CloudBridge.onModMessage(text);
      ControlPanel.log("mod", text);
      // Into the game's own log as well, so a stop can be looked up afterwards.
      LOGGER.info("[World Autofish] {}", text);
      if (mc.player != null) {
         // Straight to the HUD: through the chat listener the mod would read its own words as server messages.
         mc.gui.hud.setOverlayMessage(Component.literal(text), false);
      }
   }

   // ---------------------------------------------------------------- Auto-reply

   private final AutoReply autoReply = new AutoReply();
   private String pendingReply;
   private String pendingReplyTo;
   private long pendingReplyAt;

   /** Autofishing or mining, on a break, or about to start again by itself: auto-replies are on. */
   private boolean autoReplyActive() {
      return this.phase != AutoFishClient.Phase.OFF || this.breakUntil != 0L || this.retryAt != 0L;
   }

   /** While autofishing or mining: answer a private message, or a public line with the player's name. */
   private void autoReplyTo(String line, String sender, boolean whisper) {
      Minecraft mc = Minecraft.getInstance();
      if (!AutoReply.enabled() || !this.autoReplyActive() || !hasWorld(mc) || mc.player == null) {
         return;
      }
      AutoReply.Incoming in = AutoReply.classify(line, sender, whisper, mc.player.getGameProfile().name());
      String command = this.pendingReply != null ? null : this.autoReply.reply(in, System.currentTimeMillis(), Math.random());
      if (command != null) {
         this.pendingReply = command;
         this.pendingReplyTo = in.sender();
         // 1.5 to 3.5 seconds later.
         this.pendingReplyAt = System.currentTimeMillis() + 1500L + (long)(Math.random() * 2000.0);
      } else if (AutoReply.looksPrivate(line)) {
         // Not answered: keep the line (and why), so a format the reader does not know can be fixed.
         AutoReply.logUnanswered(FabricLoader.getInstance().getConfigDir(), line, sender, whisper,
            in == null ? "not read as a message to you" : this.pendingReply != null ? "another reply was waiting" : "limit: one reply per person a minute, six a minute");
      }
   }

   private void sendAutoReply(Minecraft mc) {
      if (this.pendingReply == null || System.currentTimeMillis() < this.pendingReplyAt) {
         return;
      }
      String command = this.pendingReply;
      this.pendingReply = null;
      if (this.autoReplyActive() && hasWorld(mc) && mc.player != null) {
         mc.player.connection.sendCommand(command);
         ControlPanel.log("mod", "Auto-reply: /" + command);
         message(mc, "Auto-replied to " + this.pendingReplyTo + ".");
      }
   }

   // ---------------------------------------------------------------- Stop schedule

   private long runStartedAt;
   private int runStartMinute;
   /** When the current stint of fishing began (0: not fishing); breaks come after two hours of it. */
   private long fishingSince;
   /** During a break: when fishing starts again (0: no break). */
   private long breakUntil;

   /**
    * The F12 schedule, checked every tick: breaks (fish two hours, rest 30 minutes, start again) and
    * the stop times (after a time, or at a clock time), which count the whole run, breaks included.
    */
   private void checkSchedule(Minecraft mc) {
      long now = System.currentTimeMillis();
      int minute = java.time.LocalTime.now().toSecondOfDay() / 60;
      if (this.breakUntil != 0L && (this.session || this.phase != AutoFishClient.Phase.OFF)) {
         // Something was started by hand (F7, or the dashboard) during the break: the break is over.
         this.breakUntil = 0L;
      }
      boolean onBreak = this.breakUntil != 0L;
      if (!this.session && this.phase != AutoFishClient.Phase.MINE_COAL && !onBreak) {
         this.runStartedAt = 0L;
         this.fishingSince = 0L;
         return;
      }
      boolean inGame = hasWorld(mc) && this.player != null;
      if (this.runStartedAt == 0L) {
         this.runStartedAt = now;
         this.runStartMinute = minute;
         String summary = RunSchedule.summary();
         if (summary != null && inGame) {
            message(mc, summary);
         }
      }
      if (!this.session) {
         this.fishingSince = 0L;
      } else if (this.fishingSince == 0L) {
         this.fishingSince = now;
      }
      String reason = RunSchedule.due(this.runStartedAt, this.runStartMinute, now, minute);
      if (reason != null) {
         if (onBreak) {
            this.breakUntil = 0L;
            this.runStartedAt = 0L;
            if (inGame) {
               message(mc, reason + " (It was on a break; fishing does not start again.)");
            }
         } else if (inGame) {
            this.runStartedAt = 0L;
            this.stopForGood(mc, this.phase == AutoFishClient.Phase.MINE_COAL ? "Coal mining off. " + reason : reason);
         }
         return;
      }
      if (onBreak) {
         if (now >= this.breakUntil && inGame) {
            this.breakUntil = 0L;
            message(mc, "Break over: back to fishing.");
            // As a restart from the dashboard: next tick retry() closes menus, takes the rod and goes back with /fishing.
            this.session = true;
            this.retries = 0;
            this.retryAt = Math.max(1L, this.clock);
         }
         return;
      }
      // Breaks start only while plainly fishing, never in the middle of selling or a menu.
      if (inGame && this.phase == AutoFishClient.Phase.FISH && RunSchedule.breakDue(this.fishingSince, now)) {
         String back = java.time.LocalTime.now().plusMinutes(RunSchedule.BREAK_MIN).withSecond(0).withNano(0).toString();
         this.stopForGood(mc, "Break: " + RunSchedule.duration(RunSchedule.BREAK_MIN) + " after " + RunSchedule.duration(RunSchedule.FISH_MIN)
            + " of fishing. Starts again by itself at " + back + " (F8 cancels).");
         // After the stop, which ends any break.
         this.breakUntil = now + RunSchedule.BREAK_MIN * 60_000L;
         this.fishingSince = 0L;
      }
   }

   // ---------------------------------------------------------------- World Autofish Cloud

   /**
    * What the online integration (CloudBridge) may read and ask for. Every action reuses the
    * routine's own paths: the control page's Start and Sell presses, stopForGood, the retry after a
    * problem, and the walk back after a sale. Client thread only.
    */
   final class CloudAccess implements ModControl {
      @Override
      public boolean inWorld() {
         return hasWorld(Minecraft.getInstance());
      }

      @Override
      public String phase() {
         return AutoFishClient.this.phase.name();
      }

      @Override
      public boolean sessionOn() {
         return AutoFishClient.this.session;
      }

      @Override
      public boolean retrying() {
         return AutoFishClient.this.phase == AutoFishClient.Phase.OFF && AutoFishClient.this.retryAt != 0L;
      }

      @Override
      public boolean selling() {
         return AutoFishClient.this.isSelling();
      }

      @Override
      public String doing() {
         return AutoFishClient.this.doing();
      }

      @Override
      public String island() {
         Minecraft mc = Minecraft.getInstance();
         return mc.level == null ? null : AutoFishClient.this.islandNameHere(mc);
      }

      @Override
      public boolean voidIsland() {
         Minecraft mc = Minecraft.getInstance();
         return mc.level != null && AutoFishClient.this.onVoidIsland(mc);
      }

      @Override
      public int freeSlots() {
         return this.ready() ? AutoFishClient.this.freeSlots() : 0;
      }

      @Override
      public int fishCount() {
         return this.ready() ? AutoFishClient.this.countFish(false) : 0;
      }

      /** The routine has taken the current player over (it does at the start of every tick in a world). */
      private boolean ready() {
         Minecraft mc = Minecraft.getInstance();
         return hasWorld(mc) && AutoFishClient.this.player == mc.player;
      }

      @Override
      public void start() {
         AutoFishClient.this.panelStart = true;
      }

      @Override
      public void cancelQueued() {
         AutoFishClient.this.panelStart = false;
         AutoFishClient.this.panelSell = 0;
      }

      @Override
      public void stopAll(String text) {
         Minecraft mc = Minecraft.getInstance();
         if (AutoFishClient.this.phase == AutoFishClient.Phase.MINE_COAL) {
            AutoFishClient.this.stopForGood(mc, "Coal mining off.");
         } else {
            AutoFishClient.this.stopForGood(mc, text);
         }
      }

      @Override
      public void restart() {
         Minecraft mc = Minecraft.getInstance();
         if (AutoFishClient.this.phase != AutoFishClient.Phase.OFF || AutoFishClient.this.retryAt != 0L) {
            AutoFishClient.this.stopForGood(mc, "Restarting from the dashboard.");
         }
         // Next tick retry() starts over from the island's landing, as after a problem.
         AutoFishClient.this.session = true;
         AutoFishClient.this.retries = 0;
         AutoFishClient.this.retryAt = Math.max(1L, AutoFishClient.this.clock);
      }

      @Override
      public void sell() {
         AutoFishClient.this.panelSell = 1;
      }

      @Override
      public String returnToSpot() {
         return AutoFishClient.this.cloudReturnToSpot(Minecraft.getInstance());
      }
   }

   /** The dashboard's "return to the fishing spot": calls off a selling trip and walks back as after a sale. */
   private String cloudReturnToSpot(Minecraft mc) {
      switch (this.phase) {
         case FISH, FIND_SHORE, TO_SHORE, ENTER_WATER, RETURN -> {
            // At the spot, or on the way to one already.
            return null;
         }
         case OFF -> {
            return "Autofishing is off. Use Start: it walks to the fishing spot by itself.";
         }
         case MINE_COAL -> {
            return "Coal mining is on, not autofishing.";
         }
         case MULTIPLIER, TRASH, CRATE -> {
            return "Busy right now (" + this.doing() + "). Try again in a moment.";
         }
         case LEAVE_WATER -> {
            return "Getting out of the water to sell. Try again in a moment.";
         }
         default -> {
            // On the way to Captain Pinkfin or in his menus.
            if (!this.session) {
               // A sale started by hand while autofishing was off: there is no fishing to go back to.
               return "Autofishing is off; this sale was started by hand. Use Start: it walks to the fishing spot by itself.";
            }
            if (this.player == null || this.fishingSpot == null) {
               return "There is no known fishing spot to go back to.";
            }
            if (!this.player.containerMenu.getCarried().isEmpty()) {
               return "Moving fish in the selling menu right now. Try again in a moment.";
            }
            if (this.player.containerMenu != this.player.inventoryMenu) {
               this.player.closeContainer();
            }
            this.vendor = null;
            this.vendorRootScreen = null;
            this.settling = false;
            this.resumeFishing = true;
            this.headBack(mc, "Selling called off from the dashboard.");
            return null;
         }
      }
   }

   private static enum Phase {
      OFF,
      FISH,
      MINE_COAL,
      FIND_SHORE,
      TO_SHORE,
      TO_VENDOR,
      FACE_VENDOR,
      OPEN_VENDOR,
      OPEN_FISH_MENU,
      DEPOSIT_FISH,
      COMMIT_DEPOSIT,
      WAIT_FOR_SALE,
      RETURN,
      MULTIPLIER,
      TRASH,
      CRATE,
      ENTER_WATER,
      LEAVE_WATER;
   }
}
