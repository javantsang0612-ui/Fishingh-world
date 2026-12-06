package io.github.worldautofish.mine;

import io.github.worldautofish.MineActions;
import io.github.worldautofish.MineBody;
import io.github.worldautofish.MineEvents;
import io.github.worldautofish.MineWorld;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * BASELINE COPY, DO NOT CHANGE.
 *
 * <p>The F7 coal miner exactly as it was in AutoFishClient in 1.14.3 (and 1.16.0): mineCoal,
 * walkToMiningTarget, skipMiningTarget, clearMiningTarget, resetCoalMining, stopCoalBreak, the
 * MINE_COAL branch of steerAlongPath, aim and turnStep, and the 1.14.3 teleport reset from
 * afterServerPosition. Ported line for line from ClientLevel/LocalPlayer/MultiPlayerGameMode to
 * MineWorld/MineBody/MineActions, with its own copies of the planner (LegacyPlanner), WalkPath
 * (LegacyWalkPath) and PathSteering (LegacyPathSteering), so later changes to the mod's miner do
 * not change this baseline. The MineEvents calls are measurement only.
 *
 * <p>Fields named as in AutoFishClient: {@code delay}, {@code walkingPath}, {@code walkingStep},
 * {@code walkingProgress} and {@code replans} were AutoFishClient's shared fields; in MINE_COAL
 * only the miner used them.
 */
public final class LegacyMiner {
   private static final int MINE_RESET_SETTLE_TICKS = 6;
   private LegacyPlanner.Target miningTarget;
   private final Map<BlockPos, Long> skippedMiningBlocks = new HashMap<>();
   private boolean breakingBlock;
   private int mineAttemptTicks;
   private int delay;
   private List<Vec3> walkingPath = List.of();
   private int walkingStep;
   private final LegacyPathSteering.Progress walkingProgress = new LegacyPathSteering.Progress();
   private int replans;
   private MineEvents events = MineEvents.NONE;

   public void setEvents(MineEvents events) {
      this.events = events == null ? MineEvents.NONE : events;
   }

   /** toggleCoalMining switching it on: stopForGood (which ran resetCoalMining), then delay = 0. */
   public void start() {
      this.delay = 0;
   }

   public boolean breaking() {
      return this.breakingBlock;
   }

   public BlockPos targetBlock() {
      return this.miningTarget == null ? null : this.miningTarget.block();
   }

   public List<Vec3> path() {
      return this.walkingPath;
   }

   public int skippedCount() {
      return this.skippedMiningBlocks.size();
   }

   public int delay() {
      return this.delay;
   }

   /** resetCoalMining. */
   public void reset(MineActions mc) {
      this.clearMiningTarget(mc);
      this.skippedMiningBlocks.clear();
   }

   /** afterServerPosition, mining and moved up by 2 or more: resetCoalMining, resetWalkingPath, walk/jump off, delay 6. */
   public void teleportedUp(MineActions mc) {
      this.reset(mc);
      this.resetWalkingPath();
      this.delay = MINE_RESET_SETTLE_TICKS;
      this.events.resetByTeleport();
   }

   /** stopCoalBreak. */
   public void stopBreak(MineActions mc) {
      if (this.breakingBlock) {
         mc.stopDestroy();
      }
      this.breakingBlock = false;
   }

   /** mineCoal after its pickaxe and isUsingItem checks. */
   public void tick(MineWorld level, MineBody player, MineActions mc) {
      if (this.miningTarget == null) {
         if (this.delay > 0) {
            this.delay--;
            return;
         }
         this.skippedMiningBlocks.values().removeIf(until -> until <= level.gameTime());
         this.miningTarget = LegacyPlanner.find(level, player, this.skippedMiningBlocks.keySet());
         if (this.miningTarget == null) {
            this.delay = 12;
            this.events.noTarget();
            return;
         }
         this.resetWalkingPath();
         this.walkingPath = this.miningTarget.path();
         this.events.targetChosen(this.miningTarget.block(), this.miningTarget.kind(), this.walkingPath.size());
      }

      BlockPos block = this.miningTarget.block();
      BlockGetter blocks = level.blocks();
      if (!level.hasChunk(block.getX() >> 4, block.getZ() >> 4) || !LegacyPlanner.isMineable(blocks.getBlockState(block))) {
         this.events.targetGone(block);
         this.clearMiningTarget(mc);
         this.delay = 3;
         return;
      }
      Vec3 eye = player.eyePosition();
      BlockHitResult hit = LegacyPlanner.visibleHit(level, player, eye, block);
      if (hit == null || !LegacyPlanner.withinReach(player, eye, hit, 0.0)
         || LegacyPlanner.supportsPlayer(player.position(), player.bbWidth() / 2.0F, block)) {
         this.walkToMiningTarget(level, player, mc);
         return;
      }

      Vec3 aim = hit.getLocation().subtract(eye);
      float yaw = (float)Math.toDegrees(Math.atan2(-aim.x, aim.z));
      float pitch = (float)-Math.toDegrees(Math.atan2(aim.y, aim.horizontalDistance()));
      if (!this.aim(player, mc, yaw, pitch)) {
         this.stopBreak(mc);
         return;
      }
      BlockHitResult aimedHit = LegacyPlanner.aimedHit(level, player, block);
      if (aimedHit == null || ++this.mineAttemptTicks > 200) {
         this.skipMiningTarget(level, mc, aimedHit == null ? "aim missed" : "took too long");
         return;
      }
      boolean swung = this.breakingBlock
         ? mc.continueDestroy(block, aimedHit.getDirection())
         : mc.startDestroy(block, aimedHit.getDirection());
      this.breakingBlock = mc.destroying();
      if (swung) {
         mc.swing(block, aimedHit.getDirection());
      }
   }

   private void walkToMiningTarget(MineWorld level, MineBody player, MineActions mc) {
      this.stopBreak(mc);
      if (this.walkingPath.isEmpty()) {
         this.walkingPath = LegacyPlanner.approach(level, player, this.miningTarget.block());
         this.walkingStep = 0;
      }

      this.walkingStep = LegacyWalkPath.advance(this.walkingPath, this.walkingStep, player.position(), player.onGround());
      if (this.walkingStep == this.walkingPath.size()) {
         this.skipMiningTarget(level, mc, this.walkingPath.isEmpty() ? "no route" : "route ended out of reach");
      } else {
         this.steerAlongPath(level, player, mc);
      }
   }

   /** steerAlongPath with phase == MINE_COAL. */
   private void steerAlongPath(MineWorld level, MineBody player, MineActions mc) {
      Vec3 target = this.walkingPath.get(this.walkingStep);
      Vec3 position = player.position();
      Vec3 toTarget = target.subtract(position);
      if (this.walkingProgress.stalled(this.walkingStep, toTarget.length())) {
         if (++this.replans > 2) {
            this.skipMiningTarget(level, mc, "walking stalled");
         } else {
            this.walkingPath = List.of();
            this.walkingProgress.reset();
            this.events.replanned();
         }
         return;
      }

      float wanted = (float)Math.toDegrees(Math.atan2(-toTarget.x, toTarget.z));
      float error = Mth.wrapDegrees(wanted - player.yaw());
      float newYaw = player.yaw() + turnStep(error);
      mc.look(newYaw, Mth.approach(player.pitch(), 0.0F, 6.0F));
      Vec3 next = this.walkingStep + 1 < this.walkingPath.size() ? this.walkingPath.get(this.walkingStep + 1) : null;
      Vec2 walkingInput = LegacyPathSteering.movement(position, player.velocity(), target, next, player.yaw());
      boolean walk = walkingInput.lengthSquared() > 1.0E-4F;
      boolean jump = walk && player.onGround() && toTarget.y > 0.61;
      mc.steer(walkingInput, walk, jump);
   }

   private void skipMiningTarget(MineWorld level, MineActions mc, String reason) {
      this.events.targetSkipped(this.miningTarget.block(), reason);
      this.skippedMiningBlocks.put(this.miningTarget.block(), level.gameTime() + 100L);
      this.clearMiningTarget(mc);
      this.delay = 4;
   }

   private void clearMiningTarget(MineActions mc) {
      this.stopBreak(mc);
      this.miningTarget = null;
      this.mineAttemptTicks = 0;
   }

   /** resetWalkingPath (the parts the miner uses). */
   private void resetWalkingPath() {
      this.walkingPath = List.of();
      this.walkingStep = 0;
      this.walkingProgress.reset();
      this.replans = 0;
   }

   private boolean aim(MineBody player, MineActions mc, float var1, float var2) {
      float var3 = Mth.wrapDegrees(var1 - player.yaw());
      float var4 = var2 - player.pitch();
      mc.look(player.yaw() + turnStep(var3), Mth.approach(player.pitch(), var2, 6.0F));
      return Math.abs(var3) <= 1.0F && Math.abs(var4) <= 1.0F;
   }

   private static float turnStep(float var0) {
      return Math.abs(var0) <= 1.0F ? var0 : Mth.clamp(var0 * 0.35F, -14.0F, 14.0F);
   }
}
