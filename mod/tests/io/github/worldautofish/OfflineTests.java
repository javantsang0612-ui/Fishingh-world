package io.github.worldautofish;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

public class OfflineTests {
   static int fails = 0;
   // --- Control page
   static void controlPanelChecks() {
      check("chat text keeps one clean line", ControlPanel.clean("  /fishing §cnow\nplease\u0007 "), "/fishing cnow please");
      check("chat text is cut at 256", ControlPanel.clean("x".repeat(400)).length(), 256);
      check("json escapes quotes, markup and control characters",
         new ControlPanel.Json().put("a", "say \"hi\" <b>\n\u0001\\").put("n", 3L).put("d", 1.26).put("t", true).put("z", (String)null).end(),
         "{\"a\":\"say \\\"hi\\\" \\u003cb\\u003e\\n\\u0001\\\\\",\"n\":3,\"d\":1.3,\"t\":true,\"z\":null}");
      check("json escapes a lone surrogate", new ControlPanel.Json().put("a", "x\ud83dy").end(), "{\"a\":\"x\\ud83dy\"}");
      check("json keeps a proper emoji", new ControlPanel.Json().put("a", "\ud83d\ude00").end(), "{\"a\":\"\ud83d\ude00\"}");
      try {
         java.net.InetAddress loopback = java.net.InetAddress.getByName("127.0.0.1");
         java.net.InetAddress phone = java.net.InetAddress.getByName("192.168.1.20");
         java.util.Map<String, String> none = java.util.Map.of();
         check("this computer, asked for as localhost, gets in", ControlPanel.allowed(loopback, java.util.Map.of("host", "localhost:8765"), none), true);
         check("this computer by IPv6 name gets in", ControlPanel.allowed(loopback, java.util.Map.of("host", "[::1]:8765"), none), true);
         check("a website pointing its name at this computer does not", ControlPanel.allowed(loopback, java.util.Map.of("host", "evil.example:8765"), none), false);
         check("no Host header does not", ControlPanel.allowed(loopback, none, none), false);
         check("a phone without the key does not", ControlPanel.allowed(phone, java.util.Map.of("host", "localhost:8765"), none), false);
         check("an empty key never matches", ControlPanel.allowed(phone, none, java.util.Map.of("key", "")), false);
         int[] pixels = {0xFF0000, 0x00FF00, 0x0000FF, 0x102030, 0xFFFFFF, 0x000000};
         byte[] png = ControlPanel.png(3, 2, pixels);
         java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
         boolean same = image != null && image.getWidth() == 3 && image.getHeight() == 2;
         for (int i = 0; same && i < 6; i++) {
            same = (image.getRGB(i % 3, i / 3) & 0xFFFFFF) == pixels[i];
         }
         check("the screen picture is a valid PNG with the same pixels", same, true);
      } catch (Exception e) {
         check("control page checks ran", e.toString(), "no exception");
      }
   }

   static void check(String what, Object got, Object want) {
      boolean ok = java.util.Objects.equals(got, want);
      if (!ok) fails++;
      System.out.println((ok ? "PASS " : "FAIL ") + what + " -> " + got + (ok ? "" : " (wanted " + want + ")"));
   }

   static void miningChecks() {
      SharedConstants.tryDetectVersion();
      Bootstrap.bootStrap();
      BlockPos coal = new BlockPos(4, 64, 0);
      BlockPos cobblestone = new BlockPos(1, 64, 0);
      BlockPos stone = new BlockPos(2, 64, 0);
      Map<BlockPos, BlockState> blocks = new HashMap<>();
      blocks.put(coal, Blocks.COAL_ORE.defaultBlockState());
      blocks.put(cobblestone, Blocks.COBBLESTONE.defaultBlockState());
      blocks.put(stone, Blocks.STONE.defaultBlockState());
      BlockGetter mine = new BlockGetter() {
         public BlockState getBlockState(BlockPos pos) { return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState()); }
         public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
         public BlockEntity getBlockEntity(BlockPos pos) { return null; }
         public int getHeight() { return 384; }
         public int getMinY() { return -64; }
      };

      Vec3 eye = new Vec3(0.5, 64.5, 0.5);
      CollisionContext collision = CollisionContext.empty();
      check("dig the first cobblestone toward buried coal", CoalMinePlanner.firstFillerToward(mine, eye, coal, collision), cobblestone);
      blocks.remove(cobblestone);
      check("chain through the next stone toward buried coal", CoalMinePlanner.firstFillerToward(mine, eye, coal, collision), stone);
      blocks.remove(stone);
      check("exposed coal needs no tunneling", CoalMinePlanner.firstFillerToward(mine, eye, coal, collision), null);
      blocks.put(cobblestone, Blocks.BEDROCK.defaultBlockState());
      blocks.put(stone, Blocks.STONE.defaultBlockState());
      check("do not tunnel through bedrock to a stone behind it", CoalMinePlanner.firstFillerToward(mine, eye, coal, collision), null);
      check("stone can be mined as a fallback", CoalMinePlanner.isMineable(blocks.get(stone)), true);
      check("cobblestone can be mined as a fallback", CoalMinePlanner.isMineable(Blocks.COBBLESTONE.defaultBlockState()), true);
      check("the miner does not target bedrock", CoalMinePlanner.isMineable(blocks.get(cobblestone)), false);
      check("a block supporting the player is detected", CoalMinePlanner.supportsPlayer(new Vec3(0.5, 65, 0.5), 0.3, new BlockPos(0, 64, 0)), true);
   }

   /** The F7 miner's block grid: fluids and blocks that hurt are marked, and chunk data or unloads reach it (MineGrid.markChunk). */
   static void mineGridChecks() {
      Map<BlockPos, BlockState> blocks = new HashMap<>();
      boolean[] loaded = {true};
      BlockGetter level = new BlockGetter() {
         public BlockState getBlockState(BlockPos pos) { return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState()); }
         public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
         public BlockEntity getBlockEntity(BlockPos pos) { return null; }
         public int getHeight() { return 384; }
         public int getMinY() { return -64; }
      };
      MineWorld world = new MineWorld() {
         public BlockGetter blocks() { return level; }
         public boolean hasChunk(int x, int z) { return loaded[0] || x != 0 || z != 0; }
         public long gameTime() { return 0L; }
         public WalkPath.Ground ground() { return null; }
      };
      BlockPos p = new BlockPos(0, 0, 0);
      byte lava = MineGrid.classify(level, p, Blocks.LAVA.defaultBlockState());
      byte water = MineGrid.classify(level, p, Blocks.WATER.defaultBlockState());
      byte magma = MineGrid.classify(level, p, Blocks.MAGMA_BLOCK.defaultBlockState());
      byte fire = MineGrid.classify(level, p, Blocks.FIRE.defaultBlockState());
      check("grid: lava is a hazard, open in shape", MineGrid.hazard(lava) && MineGrid.shape(lava) == MineGrid.OPEN, true);
      check("grid: water is a hazard, open in shape", MineGrid.hazard(water) && MineGrid.shape(water) == MineGrid.OPEN, true);
      check("grid: fire is a hazard, open in shape", MineGrid.hazard(fire) && MineGrid.shape(fire) == MineGrid.OPEN, true);
      check("grid: magma is a hazard, a full block in shape", MineGrid.hazard(magma) && MineGrid.shape(magma) == MineGrid.SOLID, true);
      check("grid: stone, coal and air are no hazards", MineGrid.classify(level, p, Blocks.STONE.defaultBlockState()) == MineGrid.FILLER
         && MineGrid.classify(level, p, Blocks.COAL_ORE.defaultBlockState()) == MineGrid.COAL && MineGrid.classify(level, p, Blocks.AIR.defaultBlockState()) == MineGrid.OPEN, true);
      check("grid: a side next to lava counts as exposed (as 1.14.3), next to magma it does not", MineGrid.exposing(lava) && !MineGrid.exposing(magma), true);

      blocks.put(new BlockPos(3, 64, 0), Blocks.STONE.defaultBlockState());
      MineGrid grid = new MineGrid();
      grid.follow(world, new Vec3(0.5, 64.0, 0.5));
      List<String> changes = new ArrayList<>();
      MineGrid.Listener listener = (x, y, z, before, after) -> changes.add(x + "," + y + "," + z + " " + before + ">" + after);
      check("grid: the stone is read", grid.code(3, 64, 0), MineGrid.FILLER);
      blocks.remove(new BlockPos(3, 64, 0));
      grid.flush(world, listener);
      check("grid: a change nobody reported is not seen yet", grid.code(3, 64, 0), MineGrid.FILLER);
      grid.markChunk(5, 5);
      grid.flush(world, listener);
      check("grid: chunk data far away is ignored", changes, List.of());
      grid.markChunk(0, 0);
      grid.flush(world, listener);
      check("grid: chunk data received again is read again", changes, List.of("3,64,0 " + MineGrid.FILLER + ">" + MineGrid.OPEN));
      check("grid: the block is gone", grid.code(3, 64, 0), MineGrid.OPEN);
      loaded[0] = false;
      grid.markChunk(0, 0);
      grid.flush(world, listener);
      check("grid: an unloaded chunk reads as unloaded", grid.code(3, 64, 0) == MineGrid.UNLOADED && grid.code(-1, 64, 0) != MineGrid.UNLOADED, true);
   }

   public static void main(String[] a) {
      miningChecks();
      mineGridChecks();
      // --- Math game text
      check("plain", FishingMathGame.solve("8 + 6 = ?"), 14L);
      check("colour codes", FishingMathGame.solve("§a8 §2+ §96 §b= §a?"), 14L);
      check("zero-width spaces", FishingMathGame.solve("8​ ‌+‍ 6⁠ = ?"), 14L);
      check("styled digits", FishingMathGame.solve("𝟴 + 𝟲 = ?"), 14L);
      check("fullwidth", FishingMathGame.solve("８ ＋ ６ ＝ ？"), 14L);
      check("minus sign", FishingMathGame.solve("20 − 6 = ?"), 14L);
      check("times x", FishingMathGame.solve("7 x 2 = ?"), 14L);
      check("times ×", FishingMathGame.solve("7 × 2 = ?"), 14L);
      check("divide", FishingMathGame.solve("28 ÷ 2 = ?"), 14L);
      check("inexact divide", FishingMathGame.solve("7 / 2 = ?"), null);
      check("precedence", FishingMathGame.solve("2 + 3 * 4 = ?"), 14L);
      check("negative", FishingMathGame.solve("3 - -11 = ?"), 14L);
      check("not a sum", FishingMathGame.solve("Fishing Math Game"), null);
      check("level range not a sum", FishingMathGame.solve("Level 5-10"), null);
      check("what is", FishingMathGame.solve("What is 9+5?"), 14L);
      check("clean answer '1 8'", FishingMathGame.clean("§a1 §d8"), "18");
      check("clean answer zero-width", FishingMathGame.clean("1​8"), "18");
      // --- Button names
      check("sell fish button", VendorMenu.sellScore("sellfish") > 0, true);
      check("sell button", VendorMenu.sellScore("sell") > 0, true);
      check("close not sell", VendorMenu.sellScore("close"), 0);
      check("confirm beats sell", VendorMenu.confirmScore("confirmsale") > VendorMenu.confirmScore("sell"), true);
      check("cancel not confirm", VendorMenu.confirmScore("cancelsale"), 0);
      // --- Fish lore against menu summaries.
      check("fish lore", CatchFilter.fishLore(List.of("§7Rarity: §dExotic", "§7Weight: 3.2 kg", "§aSell to Captain Pinkfin for $120")), true);
      check("fish lore, other wording", CatchFilter.fishLore(List.of("⚖ Weight: 3.2 kg", "Worth: $120")), true);
      check("totals item is not a fish", CatchFilter.fishLore(List.of("Total weight: 0 kg", "Total value: $0")), false);
      check("totals with a rarity are not a fish", CatchFilter.fishLore(List.of("Common x12", "Total weight: 52.3 kg", "Total value: $1,234")), false);

      // --- Rarity lines, however they are written.
      check("rarity: exotic", CatchFilter.rarityOf(CatchFilter.clean("§7Rarity: §dExotic")), "exotic");
      check("star exotic", CatchFilter.rarityOf(CatchFilter.clean("§d§l✦ EXOTIC ✦")), "exotic");
      check("legendary fish", CatchFilter.rarityOf(CatchFilter.clean("§6§lLEGENDARY FISH")), "legendary");
      check("mythic with private-use icon", CatchFilter.rarityOf(CatchFilter.clean("\uE123 Mythic")), "mythic");
      check("not a rarity", CatchFilter.rarityOf(CatchFilter.clean("Caught in the Deep Sea")), null);

      // --- Pathfinding on a made-up island: ground at y=64 in a 60x60 area, a wall with one gap,
      // a pond to avoid, and a 1-block step up.
      FakeGround g = new FakeGround();
      Vec3 start = new Vec3(5.5, 64, 5.5);
      Vec3 npc = new Vec3(50.5, 65, 50.5);
      long t0 = System.nanoTime();
      List<Vec3> path = WalkPath.findNear(g, start, npc, 2.0);
      long ms = (System.nanoTime() - t0) / 1_000_000;
      check("path found", !path.isEmpty(), true);
      if (!path.isEmpty()) {
         Vec3 end = path.getLast();
         double dx = end.x - npc.x, dz = end.z - npc.z;
         check("path ends within reach radius", Math.sqrt(dx * dx + dz * dz) <= 2.0, true);
         boolean wet = false, inWall = false;
         for (int i = 0; i + 1 < path.size(); i++) {
            for (int s = 0; s <= 20; s++) {
               Vec3 p = path.get(i).lerp(path.get(i + 1), s / 20.0);
               int x = Mth.floor(p.x), z = Mth.floor(p.z);
               if (g.pond(x, z)) wet = true;
               if (g.wall(x, z)) inWall = true;
            }
         }
         check("path avoids the pond", wet, false);
         check("path does not cross the wall", inWall, false);
         System.out.println("     " + path.size() + " waypoints, length " + String.format("%.1f", length(path)) + " blocks, search " + ms + " ms");

         // --- Walk it with keyboard-style input in a simple movement model.
         Sim sim = new Sim(start, 0f, 0f);
         Human human = new Human();
         int step = 0, ticks = 0, sprintTicks = 0, stoppedTurns = 0;
         double worstOff = 0;
         while (ticks < 2000) {
            ticks++;
            step = WalkPath.advance(path, step, sim.pos, true);
            if (step >= path.size()) break;
            Human.Keys k = human.walk(sim.pos, true, sim.yaw, path, step, true, sim);
            if (k.arrived()) break;
            if (!k.forward()) stoppedTurns++;
            if (k.sprint()) sprintTicks++;
            sim.move(k.forward(), k.sprint(), path.get(step).y);
            worstOff = Math.max(worstOff, offPath(path, sim.pos));
         }
         double dx2 = sim.pos.x - path.getLast().x, dz2 = sim.pos.z - path.getLast().z;
         check("walker reaches the end", Math.sqrt(dx2 * dx2 + dz2 * dz2) < 0.8, true);
         check("walker stays within 0.6 blocks of the path", worstOff < 0.6, true);
         System.out.println("     " + ticks + " ticks (" + String.format("%.1f", ticks / 20.0) + " s), sprinting " + sprintTicks + " ticks, turned on the spot " + stoppedTurns + " ticks, worst drift " + String.format("%.2f", worstOff));
      }

      // The same search a few milliseconds at a time gives the same route.
      WalkPath.NearSearch stepped = WalkPath.nearSearch(g, start, npc, 2.0);
      List<Vec3> steppedPath = null;
      int calls = 0;
      while (steppedPath == null && calls < 100000) {
         calls++;
         steppedPath = stepped.step(System.nanoTime()); // deadline already passed: 32 nodes a call
      }
      check("search in steps gives the same route", path.equals(steppedPath), true);
      check("search in steps took several calls", calls > 1, true);
      check("finished search keeps its route", stepped.step(System.nanoTime()) == steppedPath, true);

      // --- Waypoints after jumping up a step early (sprint jump): no turning back to the low waypoint.
      List<Vec3> terrace = List.of(new Vec3(5.5, 64, 10.5), new Vec3(19.5, 64, 15.5), new Vec3(20.5, 65, 15.5), new Vec3(26.5, 65, 15.5));
      check("early jump moves on past the low waypoint", WalkPath.advance(terrace, 1, new Vec3(20.67, 65.0, 15.33), true), 3);
      check("early jump, a little further on", WalkPath.advance(terrace, 1, new Vec3(21.8, 65.0, 15.6), true), 3);
      check("same level: not reached yet", WalkPath.advance(terrace, 1, new Vec3(17.0, 64.0, 14.6), true), 1);
      List<Vec3> stepUp = List.of(new Vec3(0.5, 64, 0.5), new Vec3(5.5, 64, 0.5), new Vec3(6.5, 65, 0.5), new Vec3(10.5, 65, 0.5));
      check("a step up is not skipped from below", WalkPath.advance(stepUp, 2, new Vec3(6.3, 64, 0.5), true), 2);
      check("not while in the air", WalkPath.advance(terrace, 1, new Vec3(20.67, 65.0, 15.33), false), 1);
      List<Vec3> drop = List.of(new Vec3(0.5, 65, 0.5), new Vec3(5.5, 65, 0.5), new Vec3(6.5, 64, 0.5), new Vec3(12.5, 64, 0.5));
      check("early drop moves on", WalkPath.advance(drop, 1, new Vec3(7.5, 64, 0.8), true), 3);

      // A target far away (beyond one search): should still make progress.
      FakeGround big = new FakeGround();
      big.size = 400;
      List<Vec3> partial = WalkPath.findNear(big, new Vec3(5.5, 64, 5.5), new Vec3(390.5, 64, 390.5), 2.0);
      check("long walk gives a first leg", !partial.isEmpty(), true);

      // --- Shore search: walk to the nearest spot with open water in front.
      FakeTerrain island = new FakeTerrain(new FakeGround());
      ShoreSpotFinder.Search search = new ShoreSpotFinder.Search(island, new Vec3(5.5, 64, 5.5), 1.62);
      int ticks = 0;
      long t1 = System.nanoTime();
      while (!search.step(900)) ticks++;
      long searchMs = (System.nanoTime() - t1) / 1_000_000;
      ShoreSpotFinder.Plan plan = search.result();
      check("shore spot found", plan != null, true);
      if (plan != null) {
         Vec3 feet = plan.spot().feet();
         int fx = Mth.floor(feet.x), fz = Mth.floor(feet.z);
         boolean nextToPond = island.g.pond(fx + 1, fz) || island.g.pond(fx - 1, fz) || island.g.pond(fx, fz + 1) || island.g.pond(fx, fz - 1);
         check("shore spot is at the pond's edge", nextToPond, true);
         check("route ends on the spot", plan.path().getLast().distanceTo(feet) < 0.05, true);
         check("route is short (nearest shore)", length(plan.path()) < 9.0, true);
         System.out.println("     spot " + feet + " yaw " + plan.spot().yaw() + " pitch " + plan.spot().pitch() + ", " + search.looked() + " spots looked at over " + (ticks + 1) + " ticks, " + searchMs + " ms");
      }
      // --- Quiet spot: away from the landing and from a player standing there.
      ShoreSpotFinder.Search quiet = new ShoreSpotFinder.Search(new FakeTerrain(new FakeGround()), new Vec3(5.5, 64, 5.5), 1.62, false,
         List.of(new Vec3(6.0, 64, 6.0), new Vec3(9.0, 64, 4.0)));
      while (!quiet.step(900)) { }
      ShoreSpotFinder.Plan quietPlan = quiet.result();
      check("quiet spot found", quietPlan != null, true);
      if (quietPlan != null) {
         Vec3 qf = quietPlan.spot().feet();
         int qx = Mth.floor(qf.x), qz = Mth.floor(qf.z);
         boolean byPond = island.g.pond(qx + 1, qz) || island.g.pond(qx - 1, qz) || island.g.pond(qx, qz + 1) || island.g.pond(qx, qz - 1);
         check("quiet spot is still at the pond's edge", byPond, true);
         check("quiet spot is well away from the landing (> 12 blocks)", Math.hypot(qf.x - 5.5, qf.z - 5.5) > 12.0, true);
         check("quiet spot is well away from the other players (> 12 blocks)", Math.hypot(qf.x - 6.0, qf.z - 6.0) > 12.0 && Math.hypot(qf.x - 9.0, qf.z - 4.0) > 12.0, true);
         check("quiet route ends on the spot", quietPlan.path().getLast().distanceTo(qf) < 0.05, true);
         System.out.println("     quiet spot " + qf + ", " + quiet.looked() + " spots looked at");
      }
      // --- A new search from somewhere else on the island (nudged, back from selling): the quiet
      // spot is still measured from the landing, and the spot chosen before is kept.
      if (quietPlan != null) {
         Vec3 chosen = quietPlan.spot().feet();
         ShoreSpotFinder.Search again = new ShoreSpotFinder.Search(new FakeTerrain(new FakeGround()), new Vec3(8.5, 64, 24.5), 1.62, false,
            List.of(new Vec3(6.0, 64, 6.0), new Vec3(9.0, 64, 4.0)), new Vec3(5.5, 64, 5.5), chosen);
         while (!again.step(900)) { }
         ShoreSpotFinder.Plan back = again.result();
         check("search again elsewhere: back to the same quiet spot", back != null && back.spot().feet().distanceTo(chosen) < 0.01, true);
         // Without the spot chosen before, from beside the pond: not 40 blocks away from where it stands.
         ShoreSpotFinder.Search fresh = new ShoreSpotFinder.Search(new FakeTerrain(new FakeGround()), new Vec3(21.5, 64, 23.5), 1.62, false,
            List.of(new Vec3(6.0, 64, 6.0), new Vec3(9.0, 64, 4.0)), new Vec3(5.5, 64, 5.5), null);
         while (!fresh.step(900)) { }
         ShoreSpotFinder.Plan near = fresh.result();
         check("search again from a quiet place: stays near it (no wandering off)", near != null && near.spot().feet().distanceTo(new Vec3(21.5, 64, 23.5)) < 8.0, true);
      }
      // --- Void island: walk off the edge into the water below, even past a nearer pond.
      FakeGround cliffGround = new FakeGround() {
         @Override double top(int x, int z) { return z >= 50 ? Double.NaN : super.top(x, z); }
      };
      FakeTerrain cliff = new FakeTerrain(cliffGround);
      cliff.cliffZ = 50;
      ShoreSpotFinder.Search entrySearch = new ShoreSpotFinder.Search(cliff, new Vec3(5.5, 64, 30.5), 1.62, true);
      while (!entrySearch.step(900)) { }
      ShoreSpotFinder.Plan entry = entrySearch.result();
      check("void island: a way into the water found", entry != null && entry.intoWater(), true);
      if (entry != null) {
         Vec3 edge = entry.spot().feet();
         check("void island: walks off the cliff, not into the nearer pond", Mth.floor(edge.z) == 49, true);
         check("void island: faces out over the water", Math.abs(Mth.wrapDegrees(entry.spot().yaw() - 0.0F)) < 0.01F, true);
         check("void island: looks straight ahead to fish", entry.spot().pitch(), 0.0F);
         System.out.println("     edge " + edge + ", walk " + String.format("%.1f", length(entry.path())) + " blocks, drop "
            + String.format("%.1f", edge.y - cliff.cliffWater()) + " blocks into the water");
      }
      ShoreSpotFinder.Search pondEntry = new ShoreSpotFinder.Search(new FakeTerrain(new FakeGround()), new Vec3(5.5, 64, 5.5), 1.62, true);
      while (!pondEntry.step(900)) { }
      ShoreSpotFinder.Plan pondPlan = pondEntry.result();
      check("no cliff: steps into the pond instead", pondPlan != null && cliff.g.pond(Mth.floor(pondPlan.spot().feet().x + 1), Mth.floor(pondPlan.spot().feet().z))
         || pondPlan != null && new FakeGround().pond(Mth.floor(pondPlan.spot().feet().x), Mth.floor(pondPlan.spot().feet().z + 1)), true);
      check("normal shore search unchanged on the cliff island", new ShoreSpotFinder.Search(cliff, new Vec3(5.5, 64, 30.5), 1.62).step(100000), true);
      // A rock 3 blocks out from part of the edge, above the water: no walking off there.
      FakeTerrain rocky = new FakeTerrain(cliffGround) {
         @Override public double entryWater(int x, int z, double feetY) {
            return x >= 4 && x <= 6 && z == 52 ? Double.NaN : super.entryWater(x, z, feetY);
         }
      };
      rocky.cliffZ = 50;
      check("void island: no walking off toward a rock below the edge", ShoreSpotFinder.waterEntry(rocky, new Vec3(5.5, 64, 49.5)), null);
      check("void island: a clear edge beside it is fine", ShoreSpotFinder.waterEntry(rocky, new Vec3(9.5, 64, 49.5)) != null, true);
      check("void island: the plain cliff edge is fine", ShoreSpotFinder.waterEntry(cliff, new Vec3(5.5, 64, 49.5)) != null, true);

      // --- Sailing messages that mean the void island.
      check("void island message", AutoFishClient.mentionsVoidIsland("§bSailing to §5§lVoid Island§b..."), true);
      check("welcome message", AutoFishClient.mentionsVoidIsland("Welcome to the Void!"), true);
      check("'avoid' is not void", AutoFishClient.mentionsVoidIsland("Avoid the island's edge"), false);
      check("other island", AutoFishClient.mentionsVoidIsland("Sailing to Coral Island..."), false);

      FakeGround fountainGround = new FakeGround() {
         @Override boolean pond(int x, int z) { return x >= 20 && x <= 21 && z >= 20 && z <= 21; }
      };
      ShoreSpotFinder.Search fountain = new ShoreSpotFinder.Search(new FakeTerrain(fountainGround), new Vec3(15.5, 64, 15.5), 1.62);
      while (!fountain.step(900)) { }
      check("a 2x2 fountain is not a fishing spot", fountain.result(), null);

      // --- Straightened routes: a diagonal walk across open ground is one straight line.
      List<Vec3> open = WalkPath.findNear(new FakeGround(), new Vec3(2.5, 64, 40.5), new Vec3(20.5, 64, 55.5), 0.5);
      check("open-ground route is straight", open.size() <= 3, true);

      // --- Crate grouping: a 4x3x4 wooden structure among a few stray block changes.
      List<Vec3> placed = new ArrayList<>();
      for (int x = 0; x < 4; x++) for (int y = 0; y < 3; y++) for (int z = 0; z < 4; z++) placed.add(new Vec3(30.5 + x, 62.5 + y, 12.5 + z));
      placed.add(new Vec3(2.5, 64.5, 2.5));
      placed.add(new Vec3(50.5, 64.5, 40.5));
      net.minecraft.world.phys.AABB crateBox = Crate.biggestGroup(placed, new Vec3(0, 64, 0), 6);
      check("crate structure found as one group", crateBox != null && crateBox.getXsize() == 3.0 && crateBox.getZsize() == 3.0, true);
      check("stray blocks are not a crate", Crate.biggestGroup(List.of(new Vec3(1, 1, 1), new Vec3(9, 1, 9)), Vec3.ZERO, 6), null);
      List<Vec3> twoGroups = new ArrayList<>(placed);
      for (int x = 0; x < 2; x++) for (int z = 0; z < 3; z++) twoGroups.add(new Vec3(2.5 + x, 64.5, 4.5 + z));
      net.minecraft.world.phys.AABB accepted = Crate.biggestGroup(twoGroups, new Vec3(0, 64, 0), 6, box -> box.minX < 20);
      check("a group the filter turns down is skipped", accepted != null && accepted.minX < 20 && accepted.getXsize() == 1.0, true);
      check("no group passes the filter", Crate.biggestGroup(twoGroups, new Vec3(0, 64, 0), 6, box -> false), null);

      // --- Boss bar chain counter.
      int[] c = BossBars.chains("\uE001 Chains: 6/6 | 21s");
      check("chains parsed", c == null ? null : c[0] + "/" + c[1] + " " + c[2] + "s", "6/6 21s");
      check("no chains in other bars", BossBars.chains("Fishing Level 12"), null);
      // A title and a subtitle (or an action bar) arriving together both stay readable.
      BossBars.title(net.minecraft.network.chat.Component.literal("Chains: 5/6 | 20s"));
      BossBars.subtitle(net.minecraft.network.chat.Component.literal(""));
      BossBars.actionBar(net.minecraft.network.chat.Component.literal("Fishing XP +12"));
      check("counter in a title survives an empty subtitle", BossBars.texts().stream().anyMatch(t -> BossBars.chains(t) != null), true);
      BossBars.title(net.minecraft.network.chat.Component.literal("CHAIN HIT!"));
      BossBars.subtitle(net.minecraft.network.chat.Component.literal("Chains: 4/6 | 18s"));
      check("counter in a subtitle survives its title", BossBars.texts().stream().anyMatch(t -> BossBars.chains(t) != null), true);
      check("all three screen texts are kept", BossBars.texts().size(), 3);

      // --- Aiming a cast: check the solver against the game's own bobber flight.
      double worstMiss = 0;
      int solved = 0;
      for (double[] t : new double[][]{{4, -1.2}, {6, -1.0}, {8, -1.4}, {10, -1.0}, {3, -0.5}, {7, 0.3}, {9, -2.5}}) {
         Vec3 feet = new Vec3(0.5, 64, 0.5);
         Vec3 target = new Vec3(0.5 + t[0] * 0.6, 64 + t[1], 0.5 + t[0] * 0.8);
         Crate.Aim aim = Crate.aim(feet, 1.62, target, (x, y) -> true);
         if (aim == null) { System.out.println("     no aim for " + t[0] + " blocks"); continue; }
         solved++;
         worstMiss = Math.max(worstMiss, vanillaMiss(feet, 1.62, aim.yaw(), aim.pitch(), target));
      }
      check("casts solved for crates 3-10 blocks out", solved, 7);
      check("cast lands within 0.4 blocks", worstMiss < 0.4, true);
      System.out.println("     worst landing miss " + String.format("%.2f", worstMiss) + " blocks");
      check("crate 25 blocks out is out of reach", Crate.aim(new Vec3(0.5, 64, 0.5), 1.62, new Vec3(25.5, 63, 0.5), (x, y) -> true), null);
      controlPanelChecks();
      islandChecks();
      crateAimChecks();
      System.out.println("\n" + (fails == 0 ? "ALL PASSED" : fails + " FAILED"));
   }

   /**
    * A mock sea with a crate in it: wood 5 x 5 x 4 standing in the water around (12, 63..66, 0), iron
    * bars up its four corners and across the middle of each side, the chain counter floating over it.
    * On the shore (x <= 1) a wooden dock with a lantern chain. The player stands on the dock.
    */
   static int crateWorld(int x, int y, int z, boolean withBars, int crateX) {
      if (x <= 1 && y == 63 && Math.abs(z) <= 6) return Crate.PART_BODY;                 // the dock
      if (x == 1 && z == 5 && (y == 64 || y == 65)) return Crate.PART_BARS;              // a lantern chain on it
      int dx = x - crateX;
      if (Math.abs(dx) <= 2 && Math.abs(z) <= 2 && y >= 63 && y <= 66) {
         boolean corner = Math.abs(dx) == 2 && Math.abs(z) == 2;
         boolean sideMiddle = (Math.abs(dx) == 2 && z == 0 || dx == 0 && Math.abs(z) == 2) && y == 65;
         boolean shell = Math.abs(dx) == 2 || Math.abs(z) == 2 || y == 66 || y == 63;
         if (withBars && (corner || sideMiddle)) return Crate.PART_BARS;
         return shell ? Crate.PART_BODY : Crate.PART_NONE;
      }
      return Crate.PART_NONE;
   }

   /** The game's own bobber flight through the mock world: the first block it runs into, or null (water, or nothing). */
   static net.minecraft.core.BlockPos flyVanilla(Vec3 feet, double eye, float yRot, float xRot, java.util.function.Predicate<net.minecraft.core.BlockPos> solid) {
      float yCos = Mth.cos(-yRot * (float) (Math.PI / 180.0) - (float) Math.PI);
      float ySin = Mth.sin(-yRot * (float) (Math.PI / 180.0) - (float) Math.PI);
      float xCos = -Mth.cos(-xRot * (float) (Math.PI / 180.0));
      float xSin = Mth.sin(-xRot * (float) (Math.PI / 180.0));
      double x = feet.x - ySin * 0.3, y = feet.y + eye, z = feet.z - yCos * 0.3;
      Vec3 v = new Vec3(-ySin, Mth.clamp(-(xSin / xCos), -5.0F, 5.0F), -yCos);
      v = v.scale(0.6 / v.length() + 0.5);
      for (int i = 0; i < 200; i++) {
         v = v.add(0, -0.03, 0);
         for (int k = 1; k <= 32; k++) {
            net.minecraft.core.BlockPos at = net.minecraft.core.BlockPos.containing(x + v.x * k / 32.0, y + v.y * k / 32.0, z + v.z * k / 32.0);
            if (solid.test(at)) return at;
         }
         x += v.x; y += v.y; z += v.z;
         v = v.scale(0.92);
         if (y < 62.9) return null; // in the water
      }
      return null;
   }

   static void crateAimChecks() {
      check("iron bars are the crate's chains", Crate.partKind("iron_bars"), Crate.PART_BARS);
      check("so are chains, old name and new", Crate.partKind("chain") == Crate.PART_BARS && Crate.partKind("iron_chain") == Crate.PART_BARS, true);
      check("copper bars too", Crate.partKind("waxed_weathered_copper_bars"), Crate.PART_BARS);
      check("a chain command block is no chain", Crate.partKind("chain_command_block"), Crate.PART_NONE);
      check("a barrel is a box", Crate.partKind("barrel"), Crate.PART_BOX);
      check("planks, logs, trapdoors and wooden stairs are wood", Crate.partKind("spruce_planks") == Crate.PART_BODY && Crate.partKind("stripped_oak_log") == Crate.PART_BODY
         && Crate.partKind("dark_oak_trapdoor") == Crate.PART_BODY && Crate.partKind("oak_stairs") == Crate.PART_BODY, true);
      check("stone, sand and stone stairs are no part of a crate", Crate.partKind("stone") + Crate.partKind("sand") + Crate.partKind("stone_brick_stairs"), 0);

      Vec3 label = new Vec3(12.5, 68.5, 0.5);
      Vec3 feet = new Vec3(0.5, 64.0, 0.5);
      Crate.Parts world = (x, y, z) -> crateWorld(x, y, z, true, 12);
      Crate.Structure crate = Crate.structure(world, label, 10, 16, 6, 6.0, 0);
      check("the crate under the counter is found", crate != null, true);
      if (crate == null) return;
      check("it is the crate, not the dock with its lantern chain", crate.box().minX >= 10.0 && crate.box().maxX <= 15.0, true);
      check("its bars are known", crate.bars().size(), 4 * 4 + 4);
      check("bars make it a sure thing", crate.rank(), 3);
      System.out.println("     crate of " + crate.parts().size() + " blocks, box " + crate.box());

      java.util.function.Predicate<net.minecraft.core.BlockPos> solid = at -> world.kind(at.getX(), at.getY(), at.getZ()) != 0;
      Crate.Flight flight = (yaw, pitch) -> flyVanilla(feet, 1.62, yaw, pitch, solid);
      Crate.Shot shot = Crate.shot(crate, feet, 1.62, flight, new java.util.HashSet<>(), world);
      check("a cast at the crate is found", shot != null, true);
      if (shot != null) {
         check("the cast is aimed at one of its bars", crate.bars().contains(shot.block()), true);
         check("flown by the game's rules, it runs into the crate", crate.all().contains(shot.hit()), true);
         check("it is aimed at the crate's side, not up at the counter", shot.block().getY() <= 66, true);
         System.out.println("     aimed at " + shot.block().toShortString() + ", runs into " + shot.hit().toShortString() + ", yaw " + shot.aim().yaw() + " pitch " + shot.aim().pitch());
         java.util.Set<net.minecraft.core.BlockPos> skip = new java.util.HashSet<>(java.util.List.of(shot.block()));
         Crate.Shot second = Crate.shot(crate, feet, 1.62, flight, skip, world);
         check("after a miss another part of the crate is aimed at", second != null && !second.block().equals(shot.block()) && crate.all().contains(second.hit()), true);
      }
      // A crate held by three chains (left, middle, right): the middle one goes last, so it is aimed at first.
      Crate.Parts chained = (x, y, z) -> {
         int dx = x - 12;
         if (Math.abs(dx) <= 2 && Math.abs(z) <= 2 && y >= 63 && y <= 66) {
            return Math.abs(dx) == 2 || Math.abs(z) == 2 || y == 66 || y == 63 ? Crate.PART_BODY : Crate.PART_NONE;
         }
         return (dx == -2 || dx == 0 || dx == 2) && z == 0 && (y == 67 || y == 68) ? Crate.PART_BARS : Crate.PART_NONE;
      };
      Crate.Structure three = Crate.structure(chained, label, 10, 16, 6, 6.0, 0);
      check("three chains: the crate is found with its chains", three != null && three.bars().size() == 6, true);
      if (three != null) {
         java.util.function.Predicate<net.minecraft.core.BlockPos> solid3 = at -> chained.kind(at.getX(), at.getY(), at.getZ()) != 0;
         // From an angle, where the left chain is nearer but the middle one can be hit.
         Vec3 angled = new Vec3(6.5, 64.0, 6.5);
         Crate.Shot middle = Crate.shot(three, angled, 1.62, (yaw, pitch) -> flyVanilla(angled, 1.62, yaw, pitch, solid3), new java.util.HashSet<>(), chained);
         check("three chains: aimed at the middle chain, not the nearer side one", middle != null && middle.block().getX() == 12 && middle.block().getZ() == 0, true);
         check("three chains: the cast lands on the middle chain itself", middle != null && middle.hit().getX() == 12 && middle.hit().getZ() == 0, true);
         if (middle != null) {
            System.out.println("     middle chain: aimed at " + middle.block().toShortString() + ", runs into " + middle.hit().toShortString());
         }
         // Straight in line with the row, the side chain hides the middle one: still a cast that runs into the crate.
         Crate.Shot inLine = Crate.shot(three, feet, 1.62, (yaw, pitch) -> flyVanilla(feet, 1.62, yaw, pitch, solid3), new java.util.HashSet<>(), chained);
         check("three chains in line: still a cast that runs into the crate", inLine != null && three.all().contains(inLine.hit()), true);
      }
      check("a bobber lying against the crate touches it", crate.touches(new Vec3(9.9, 64.5, 0.5)), true);
      check("a bobber in the water three blocks away does not", crate.touches(new Vec3(6.5, 62.9, 0.5)), false);

      // Every part of the crate that can be reached at all is hit when aimed at, by the game's own flight.
      int tried = 0, hit = 0;
      java.util.Map<Double, double[]> tables = new java.util.HashMap<>();
      for (net.minecraft.core.BlockPos part : crate.parts()) {
         for (Crate.Aim aim : Crate.aims(feet, 1.62, Vec3.atCenterOf(part), tables)) {
            net.minecraft.core.BlockPos ran = flight.hit(aim.yaw(), aim.pitch());
            tried++;
            if (ran != null && crate.all().contains(ran)) hit++;
         }
      }
      check("throws at any part of the crate run into the crate", hit == tried && tried > 50, true);
      System.out.println("     " + hit + " of " + tried + " throws ran into the crate");

      // A wooden crate with no bars: right under the counter it still counts, by the counter alone.
      Crate.Parts plain = (x, y, z) -> crateWorld(x, y, z, false, 12);
      Crate.Structure wooden = Crate.structure(plain, label, 10, 16, 6, 6.0, 0);
      check("a crate of plain wood under the counter is found", wooden != null && wooden.near() <= 3.0 && wooden.box().minX >= 10.0, true);
      check("without the counter, plain wood is not taken for a crate", Crate.structure(plain, new Vec3(8.5, 62.9, 0.5), 14, 6, 16, 14.0, 2) != null
         && Crate.structure(plain, new Vec3(8.5, 62.9, 0.5), 14, 6, 16, 14.0, 2).box().minX >= 10.0, false);
      // Blocks the server placed for the event are the crate, whatever they are made of.
      Crate.Parts placed = (x, y, z) -> Math.abs(x - 12) <= 1 && Math.abs(z) <= 1 && y >= 63 && y <= 64 ? Crate.PART_BODY | Crate.PART_PLACED : crateWorld(x, y, z, true, 30);
      Crate.Structure fresh = Crate.structure(placed, label, 10, 16, 6, 6.0, 0);
      check("blocks placed for the event are the crate", fresh != null && fresh.rank() == 2 && fresh.parts().size() == 18, true);
      // Too far to cast at.
      Crate.Parts far = (x, y, z) -> crateWorld(x, y, z, true, 40);
      Crate.Structure distant = Crate.structure(far, new Vec3(40.5, 68.5, 0.5), 10, 16, 6, 6.0, 0);
      java.util.function.Predicate<net.minecraft.core.BlockPos> farSolid = at -> far.kind(at.getX(), at.getY(), at.getZ()) != 0;
      check("a crate 38 blocks out: no cast reaches it", distant != null && Crate.shot(distant, feet, 1.62, (yaw, pitch) -> flyVanilla(feet, 1.62, yaw, pitch, farSolid),
         new java.util.HashSet<>(), far) == null, true);
      check("nothing by the counter: no crate", Crate.structure((x, y, z) -> 0, label, 10, 16, 6, 6.0, 0), null);
   }

   /** Telling the void island (water under the void) from an ordinary island (open water, fished from the shore). */
   static void islandChecks() {
      final int AIR = ShoreSpotFinder.CELL_AIR, WATER = ShoreSpotFinder.CELL_WATER, SOLID = ShoreSpotFinder.CELL_SOLID;
      final int PORTAL = ShoreSpotFinder.CELL_PORTAL, COVER = ShoreSpotFinder.CELL_COVER;
      // An ordinary island: land at y 63 for x < 3, a sea at y 62 beyond it.
      ShoreSpotFinder.Water sea = ShoreSpotFinder.water((x, y, z) -> x < 3 ? (y <= 63 ? SOLID : AIR) : y <= 60 ? SOLID : y <= 62 ? WATER : AIR, 0, 64, 0);
      check("open sea: seen as open water", sea.clearlyOpen(), true);
      check("open sea: not the void", sea.underVoid() || sea.mostlyCovered(), false);
      // The void island: the same sea under a sheet of portal blocks, seen from a wall 10 blocks up.
      ShoreSpotFinder.Water voidSea = ShoreSpotFinder.water((x, y, z) -> x < 3 ? (y <= 73 ? SOLID : AIR)
         : y <= 55 ? SOLID : y <= 62 ? WATER : y == 63 ? PORTAL : AIR, 0, 74, 0);
      check("water under portal blocks, 10 blocks below: the void", voidSea.underVoid(), true);
      check("water under portal blocks: not open water", voidSea.clearlyOpen(), false);
      // Standing on the bottom of the void's water, 20 blocks under the sheet.
      ShoreSpotFinder.Water fromBelow = ShoreSpotFinder.water((x, y, z) -> y <= 40 ? SOLID : y <= 62 ? WATER : y == 63 ? PORTAL : AIR, 0, 41, 0);
      check("from the bottom of the void's water: the void", fromBelow.underVoid(), true);
      check("from the bottom of the void's water: not open water", fromBelow.clearlyOpen(), false);
      // Standing in the shallows of an ordinary island.
      ShoreSpotFinder.Water shallows = ShoreSpotFinder.water((x, y, z) -> y <= 61 ? SOLID : y == 62 ? WATER : AIR, 0, 62, 0);
      check("standing in shallow open water: open water, not the void", shallows.clearlyOpen() && !shallows.underVoid(), true);
      // So deep under open water that the surface is out of view: nothing can be said.
      ShoreSpotFinder.Water deep = ShoreSpotFinder.water((x, y, z) -> y <= 0 ? SOLID : y <= 62 ? WATER : AIR, 0, 1, 0);
      check("deep under water with the surface out of view: neither", deep.clearlyOpen() || deep.underVoid(), false);
      ShoreSpotFinder.Water bridge = ShoreSpotFinder.water((x, y, z) -> y <= 61 ? SOLID : y == 62 ? WATER : y == 64 ? SOLID : AIR, 0, 66, 0);
      check("water under a solid roof is neither covered nor open", bridge.portal() + bridge.cover() + bridge.open(), 0);
      ShoreSpotFinder.Water dryPortal = ShoreSpotFinder.water((x, y, z) -> y <= 62 ? SOLID : y == 63 ? PORTAL : AIR, 0, 64, 0);
      check("portal blocks over solid ground are not the void", dryPortal.underVoid() || dryPortal.mostlyCovered(), false);
      ShoreSpotFinder.Water vines = ShoreSpotFinder.water((x, y, z) -> y <= 61 ? SOLID : y == 62 ? WATER : y == 63 && z == 0 ? COVER : AIR, 0, 64, 0);
      check("vines over one strip of an open sea: still open water", vines.clearlyOpen() && !vines.underVoid(), true);
      ShoreSpotFinder.Water sheet = ShoreSpotFinder.water((x, y, z) -> y <= 61 ? SOLID : y == 62 ? WATER : y == 63 ? COVER : AIR, 0, 64, 0);
      check("some other walk-through block over all the water: the void", sheet.underVoid(), true);
      ShoreSpotFinder.Water petals = ShoreSpotFinder.water((x, y, z) -> y <= 61 ? SOLID : y == 62 ? WATER
         : y == 63 && Math.floorMod(x, 4) == 0 ? COVER : AIR, 0, 64, 0);
      check("a cover over a quarter of the water (petals, plants): not the void", petals.underVoid(), false);
      ShoreSpotFinder.Water smallPortal = ShoreSpotFinder.water((x, y, z) -> y <= 61 ? SOLID : y == 62 ? WATER
         : y == 63 && x >= 10 && x < 13 && z >= 10 && z < 13 ? PORTAL : AIR, 0, 64, 0);
      check("a 3 x 3 portal built over an open sea is not the void", smallPortal.underVoid(), false);
      ShoreSpotFinder.Water inland = ShoreSpotFinder.water((x, y, z) -> y <= 63 ? SOLID : AIR, 0, 64, 0);
      check("no water in sight: neither", inland.clearlyOpen() || inland.underVoid() || inland.mostlyCovered(), false);

      // The island's sign.
      String sakura = "\u00a7d\u2693 Sakura Island\n\u00a77Petals on the wind. Even the fish come up early here.\n\nThe Captain doesn't talk much on\nSakura. He says the trees do\n"
         + "the talking. They don't. He's fine.\n\n\u00a76PERKS\n\u2022 +25% money from rod payouts\n\u2022 +3 XP per catch\n\n\u00a7dONLY HERE \u00a77(3% a catch)\n"
         + "\u2726 Rosetail (Mythic) 3.00-11.00kg\n\nFishing here: 3 | Caught this stop: 20%\nHeaviest: Sakurae 9.82kg\nShip sails in 25:31 \u2192 ???";
      java.util.List<IslandSign.Label> one = java.util.List.of(new IslandSign.Label(10, 70, 10, sakura), new IslandSign.Label(14, 66, 9, "Captain Pinkfin"));
      check("sign as one text: the island's name is its top line", IslandSign.name(one, 0, 0), "Sakura Island");
      check("Sakura Island is not the void island", IslandSign.saysVoid(IslandSign.name(one, 0, 0)), false);
      java.util.List<IslandSign.Label> stacked = new java.util.ArrayList<>();
      String[] lines = {"\u2693 Void Island", "Nothing below. Mind the edge.", "PERKS", "+10% XP", "ONLY HERE", "Voidfin (Mythic)", "Fishing here: 1", "Ship sails in 03:10 \u2192 Sakura Island"};
      for (int i = lines.length - 1; i >= 0; i--) {
         stacked.add(new IslandSign.Label(-5.0, 80.0 - i * 0.3, 4.0, lines[i]));
      }
      stacked.add(new IslandSign.Label(-9, 77, 4, "Captain Pinkfin"));
      check("sign as stacked lines: top line, whatever the order they come in", IslandSign.name(stacked, 0, 0), "Void Island");
      check("the void island's sign says void", IslandSign.saysVoid(IslandSign.name(stacked, 0, 0)), true);
      String next = "\u2693 Coral Reef\nPERKS\n+5% money\nONLY HERE\nClownfish\nFishing here: 2\nShip sails in 01:00 \u2192 Void Island";
      check("the next stop being the void island does not make this one it",
         IslandSign.saysVoid(IslandSign.name(java.util.List.of(new IslandSign.Label(0, 70, 3, next)), 0, 0)), false);
      check("the name of the reef", IslandSign.name(java.util.List.of(new IslandSign.Label(0, 70, 3, next)), 0, 0), "Coral Reef");
      check("no sign in sight", IslandSign.name(java.util.List.of(new IslandSign.Label(1, 65, 1, "Captain Pinkfin"), new IslandSign.Label(4, 66, 2, "Perks shop")), 0, 0), null);
      check("a sign without a name on top is no name", IslandSign.name(java.util.List.of(new IslandSign.Label(0, 70, 3, "PERKS\n+5% money\nONLY HERE\nShip sails in 01:00")), 0, 0), null);
      java.util.List<IslandSign.Label> two = java.util.List.of(new IslandSign.Label(30, 70, 0, next), new IslandSign.Label(4, 70, 0, sakura));
      check("of two signs the nearer one counts", IslandSign.name(two, 0, 0), "Sakura Island");
      check("no name is not the void", IslandSign.saysVoid(null), false);
   }

   /** The bobber flight exactly as the game runs it (FishingHook constructor and tick), mean random spread. */
   static double vanillaMiss(Vec3 feet, double eye, float yRot, float xRot, Vec3 target) {
      float yCos = Mth.cos(-yRot * (float) (Math.PI / 180.0) - (float) Math.PI);
      float ySin = Mth.sin(-yRot * (float) (Math.PI / 180.0) - (float) Math.PI);
      float xCos = -Mth.cos(-xRot * (float) (Math.PI / 180.0));
      float xSin = Mth.sin(-xRot * (float) (Math.PI / 180.0));
      double x = feet.x - ySin * 0.3, y = feet.y + eye, z = feet.z - yCos * 0.3;
      Vec3 v = new Vec3(-ySin, Mth.clamp(-(xSin / xCos), -5.0F, 5.0F), -yCos);
      double dist = v.length();
      v = v.scale(0.6 / dist + 0.5);
      for (int i = 0; i < 200; i++) {
         v = v.add(0, -0.03, 0);
         double px = x, py = y, pz = z;
         x += v.x; y += v.y; z += v.z;
         v = v.scale(0.92);
         if (v.y < 0 && py >= target.y && y < target.y) {
            double f = (py - target.y) / (py - y);
            double lx = px + (x - px) * f, lz = pz + (z - pz) * f;
            return Math.hypot(lx - target.x, lz - target.z);
         }
      }
      return 99;
   }

   /** The fake island as the shore search sees it: the pond is water with its surface at 63.89. */
   static class FakeTerrain implements ShoreSpotFinder.Terrain {
      final FakeGround g;
      FakeTerrain(FakeGround g) { this.g = g; }
      public WalkPath.Ground ground() { return g; }
      public double waterSurface(int x, int y, int z) {
         if (g.pond(x, z) && y == 63) return 63 + 8.0 / 9.0;
         if (z >= cliffZ && y == 40) return cliffWater();
         return Double.NaN;
      }
      public boolean clearRay(Vec3 a, Vec3 b) { return true; }
      public boolean currentCarriesBack(Vec3 landing, Vec3 feet) { return false; }
      /** Columns from here south have no ground: open air down to water at y=40 (the void island). */
      int cliffZ = Integer.MAX_VALUE;
      double cliffWater() { return 40 + 8.0 / 9.0; }
      public double entryWater(int x, int z, double feetY) {
         if (Double.isFinite(g.top(x, z))) return Double.NaN;
         if (g.pond(x, z)) return 63 + 8.0 / 9.0;
         if (z >= cliffZ) return cliffWater();
         return Double.NaN;
      }

   }

   static boolean reached(List<Vec3> path, int step, Vec3 pos) {
      return pos.subtract(path.get(step)).horizontalDistanceSqr() <= 0.1 || (step < path.size() - 1 && pos.subtract(path.get(step)).horizontalDistanceSqr() <= 0.36);
   }

   static double length(List<Vec3> p) { double l = 0; for (int i = 0; i + 1 < p.size(); i++) l += p.get(i).distanceTo(p.get(i + 1)); return l; }

   static double offPath(List<Vec3> path, Vec3 p) {
      double best = 1e9;
      for (int i = 0; i + 1 < path.size(); i++) {
         Vec3 a = path.get(i), b = path.get(i + 1);
         double abx = b.x - a.x, abz = b.z - a.z, len2 = abx * abx + abz * abz;
         double t = len2 == 0 ? 0 : Mth.clamp(((p.x - a.x) * abx + (p.z - a.z) * abz) / len2, 0, 1);
         double dx = a.x + t * abx - p.x, dz = a.z + t * abz - p.z;
         best = Math.min(best, Math.sqrt(dx * dx + dz * dz));
      }
      return best;
   }

   /** Very simple player movement: accelerates toward walk/sprint speed along the facing direction. */
   static final class Sim implements Human.LookSink {
      Vec3 pos; float yaw, pitch; double vx, vz;
      Sim(Vec3 p, float y, float pi) { pos = p; yaw = y; pitch = pi; }
      public float yaw() { return yaw; }
      public float pitch() { return pitch; }
      public void set(float y, float p) { yaw = y; pitch = p; }
      void move(boolean fwd, boolean sprint, double groundY) {
         double speed = fwd ? (sprint ? 0.28 : 0.216) : 0;
         double r = Math.toRadians(yaw);
         double tx = -Math.sin(r) * speed, tz = Math.cos(r) * speed;
         vx = vx * 0.546 + tx * 0.454; vz = vz * 0.546 + tz * 0.454;
         pos = new Vec3(pos.x + vx, groundY, pos.z + vz);
      }
   }

   /** Flat grass at y=64, a wall at x=25 (z 0..45, gap at z 30..32), a pond, and a raised area near the NPC. */
   static class FakeGround implements WalkPath.Ground {
      int size = 60;
      boolean wall(int x, int z) { return x == 25 && z >= 0 && z <= 45 && !(z >= 30 && z <= 32); }
      boolean pond(int x, int z) { return x >= 10 && x <= 20 && z >= 10 && z <= 22; }
      boolean raised(int x, int z) { return x >= 44 && z >= 44; }
      double top(int x, int z) {
         if (x < 0 || z < 0 || x >= size || z >= size || pond(x, z)) return Double.NaN;
         if (wall(x, z)) return 67;
         return raised(x, z) ? 65 : 64;
      }
      public double surface(int x, int y, int z) {
         double t = top(x, z);
         return Double.isFinite(t) && Math.floor(t - 1) == y ? t : Double.NaN;
      }
      public boolean clear(double x, double y, double z) {
         double h = 0.3;
         int[][] corners = {{Mth.floor(x - h), Mth.floor(z - h)}, {Mth.floor(x + h), Mth.floor(z - h)}, {Mth.floor(x - h), Mth.floor(z + h)}, {Mth.floor(x + h), Mth.floor(z + h)}};
         for (int[] c : corners) {
            double t = top(c[0], c[1]);
            if (Double.isFinite(t) && t > y + 0.001 + 0.0) {
               if (t - y > 0.0 + 1e-3) return false;
            }
         }
         return true;
      }
   }
}
