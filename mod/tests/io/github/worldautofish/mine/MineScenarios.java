package io.github.worldautofish.mine;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * The reproducible mines the miners are measured in. Every layout is built from its seed with
 * java.util.Random, so a scenario is the same block for block on every run and every machine.
 *
 * <p>Coordinates: worlds are 56 x 40 x 56 blocks from (0, 0, 0); outside is air. Mines are
 * stone / cobblestone ("filler") with coal ore, closed in by bedrock. Synthetic layouts: they are
 * not copies of the server's mines.
 */
public final class MineScenarios {
   static final BlockState STONE = Blocks.STONE.defaultBlockState();
   static final BlockState COBBLE = Blocks.COBBLESTONE.defaultBlockState();
   static final BlockState COAL = Blocks.COAL_ORE.defaultBlockState();
   static final BlockState BEDROCK = Blocks.BEDROCK.defaultBlockState();
   static final BlockState AIR = Blocks.AIR.defaultBlockState();
   /** Three simulated minutes. */
   public static final int THREE_MINUTES = 3 * 60 * 20;
   public static final int FIVE_MINUTES = 5 * 60 * 20;
   /** Where a mine reset puts the player in the mixed mine: on top of the refilled box. */
   static final Vec3 MIXED_TOP = new Vec3(26.5, 26.0, 26.5);

   private MineScenarios() {
   }

   public static List<Scenario> all() {
      return List.of(exposed(), buried(), noCoal(), blocked(), resetWhileWalking(), resetWhileMining(), mixed());
   }

   public static Scenario byName(String name) {
      for (Scenario scenario : all()) {
         if (scenario.name().equals(name)) {
            return scenario;
         }
      }
      throw new IllegalArgumentException("No scenario " + name);
   }

   /**
    * (a) Exposed coal: an open quarry. Bedrock base at y 9, a one-block filler floor at y 10 (stood
    * on at y 11) inside x, z 8..32. Filler walls three blocks thick (x or z in 8..10 and 30..32),
    * five high (y 11..15), bedrock behind them. About 18% of the inner wall faces are coal, plus
    * six coal veins hidden in the walls; 5% of the floor blocks are coal (visible from above);
    * ten coal boulders of one to three blocks and eight filler boulders (one or two high) stand on
    * the floor. The player starts in the middle (20.5, 11, 20.5), ten blocks from the walls.
    */
   public static Scenario exposed() {
      return new Scenario("exposed", "open quarry, coal on the walls and floor", 101L, THREE_MINUTES, seed -> {
         Random random = new Random(seed);
         SimWorld world = newWorld();
         box(world, 7, 9, 7, 33, 16, 33, BEDROCK);
         box(world, 8, 10, 8, 32, 16, 32, AIR);
         fillFiller(world, random, 8, 10, 8, 32, 10, 32, 0.65);
         for (int x = 8; x <= 32; x++) {
            for (int z = 8; z <= 32; z++) {
               boolean wall = x <= 10 || x >= 30 || z <= 10 || z >= 30;
               if (wall) {
                  for (int y = 11; y <= 15; y++) {
                     world.put(x, y, z, filler(random, 0.65));
                  }
               }
            }
         }
         for (int x = 10; x <= 30; x++) {
            for (int z = 10; z <= 30; z++) {
               boolean face = (x == 10 || x == 30 || z == 10 || z == 30);
               if (face) {
                  for (int y = 11; y <= 15; y++) {
                     if (random.nextDouble() < 0.18) {
                        world.put(x, y, z, COAL);
                     }
                  }
               }
            }
         }
         veins(world, random, 6, 8, 11, 8, 32, 15, 32, (x, y, z) -> x <= 9 || x >= 31 || z <= 9 || z >= 31);
         for (int x = 11; x <= 29; x++) {
            for (int z = 11; z <= 29; z++) {
               if (random.nextDouble() < 0.05) {
                  world.put(x, 10, z, COAL);
               }
            }
         }
         for (int i = 0; i < 10; i++) {
            int x = 12 + random.nextInt(17);
            int z = 12 + random.nextInt(17);
            if (Math.abs(x - 20) <= 1 && Math.abs(z - 20) <= 1) {
               continue;
            }
            int n = 1 + random.nextInt(3);
            for (int k = 0; k < n; k++) {
               world.put(x + (k == 1 ? 1 : 0), 11, z + (k == 2 ? 1 : 0), COAL);
            }
         }
         for (int i = 0; i < 8; i++) {
            int x = 12 + random.nextInt(17);
            int z = 12 + random.nextInt(17);
            if (Math.abs(x - 20) <= 1 && Math.abs(z - 20) <= 1) {
               continue;
            }
            int h = 1 + random.nextInt(2);
            for (int y = 11; y < 11 + h; y++) {
               world.put(x, y, z, filler(random, 0.65));
            }
         }
         return new Scenario.Layout(world, new Vec3(20.5, 11.0, 20.5), 0.0F, List.of());
      });
   }

   /**
    * (b) Buried coal: a solid prison-mine box of filler (65% stone, 35% cobblestone), x, z 8..32,
    * y 10..20, in a bedrock shell, with 40 coal veins of 2 to 8 blocks started at y 10..18, so
    * only a few reach the top. The player starts on top in the middle (20.5, 21, 20.5).
    */
   public static Scenario buried() {
      return new Scenario("buried", "solid box, coal veins inside, little exposed", 202L, THREE_MINUTES, seed -> {
         Random random = new Random(seed);
         SimWorld world = newWorld();
         solidBox(world, random, 0.65);
         veins(world, random, 40, 8, 10, 8, 32, 18, 32, (x, y, z) -> true);
         return new Scenario.Layout(world, new Vec3(20.5, 21.0, 20.5), 0.0F, List.of());
      });
   }

   /** (c) No coal: the box of (b) with no coal at all; only the stone/cobblestone fallback can work. */
   public static Scenario noCoal() {
      return new Scenario("nocoal", "solid box, no coal (fallback only)", 303L, THREE_MINUTES, seed -> {
         Random random = new Random(seed);
         SimWorld world = newWorld();
         solidBox(world, random, 0.65);
         return new Scenario.Layout(world, new Vec3(20.5, 21.0, 20.5), 0.0F, List.of());
      });
   }

   /**
    * (d) Blocked path. A flat filler floor (y 6..10 on bedrock, stood on at y 11) inside a bedrock
    * fence, x 7..37, z 7..33, cut in two by a bedrock wall at x 20, three high (y 11..13), with
    * door A at z 21 and door B at z 30 (each two blocks high). The player starts in the west room
    * at (14.5, 11, 21.5). In the west room three coal blocks, the nearest coal (about 9 blocks),
    * sit on an island (x 9..15, z 9..14) ringed by a trench two wide and four deep: visible, but no
    * route reaches a spot within reach of them. In the east room a 2 x 3 coal boulder stands in
    * line with door A at (24..25, 11, 20..22), visible through the door, with four more coal
    * clusters and some filler boulders further east. When the player first walks within three
    * blocks of door A from the west, the server closes it with bedrock: the walk stalls and the
    * route has to be found again, through door B.
    */
   public static Scenario blocked() {
      return new Scenario("blocked", "route cut by a wall, unreachable coal across a trench", 404L, THREE_MINUTES, seed -> {
         Random random = new Random(seed);
         SimWorld world = newWorld();
         box(world, 6, 5, 6, 38, 14, 34, BEDROCK);
         box(world, 7, 6, 7, 37, 14, 33, AIR);
         fillFiller(world, random, 7, 6, 7, 37, 10, 33, 0.65);
         box(world, 20, 11, 7, 20, 13, 33, BEDROCK);
         box(world, 20, 11, 21, 20, 12, 21, AIR);
         box(world, 20, 11, 30, 20, 12, 30, AIR);
         // The island and its trench.
         for (int x = 7; x <= 17; x++) {
            for (int z = 7; z <= 16; z++) {
               boolean island = x >= 9 && x <= 15 && z >= 9 && z <= 14;
               if (!island) {
                  box(world, x, 7, z, x, 10, z, AIR);
               }
            }
         }
         world.put(12, 11, 11, COAL);
         world.put(12, 11, 12, COAL);
         world.put(13, 11, 11, COAL);
         // East room.
         box(world, 24, 11, 20, 25, 11, 22, COAL);
         for (int i = 0; i < 4; i++) {
            int x = 27 + random.nextInt(9);
            int z = 9 + random.nextInt(23);
            int n = 3 + random.nextInt(3);
            for (int k = 0; k < n; k++) {
               world.put(x + k % 2, 11 + (k >= 4 ? 1 : 0), z + (k / 2) % 2, COAL);
            }
         }
         for (int i = 0; i < 6; i++) {
            int x = 22 + random.nextInt(15);
            int z = 8 + random.nextInt(25);
            if (Math.abs(z - 21) <= 1 && x <= 26) {
               continue;
            }
            world.put(x, 11, z, filler(random, 0.65));
         }
         List<MineSim.SimEvent> events = new ArrayList<>();
         events.add(sim -> {
            Vec3 p = sim.position();
            double dx = p.x - 20.5;
            double dz = p.z - 21.5;
            if (sim.walking() && p.x < 20.0 && dx * dx + dz * dz <= 9.0) {
               sim.serverSet(new BlockPos(20, 11, 21), BEDROCK);
               sim.serverSet(new BlockPos(20, 12, 21), BEDROCK);
               sim.doorClosedTick = sim.tickNumber() + 1;
               sim.metrics.log().add(sim.doorClosedTick + " server closed door A");
               return true;
            }
            return false;
         });
         return new Scenario.Layout(world, new Vec3(14.5, 11.0, 21.5), 0.0F, events);
      });
   }

   /** (e) The mixed mine (g); at the first tick from 15 s on where the player is walking, the server resets the mine (refill, teleport to the top). */
   public static Scenario resetWhileWalking() {
      return resetScenario("reset-walk", "mixed mine, mine reset while walking", sim -> sim.walking());
   }

   /** (f) The mixed mine (g); at the first tick from 15 s on where a block is being broken, the server resets the mine. */
   public static Scenario resetWhileMining() {
      return resetScenario("reset-mine", "mixed mine, mine reset while breaking a block", sim -> sim.breakingNow());
   }

   private static Scenario resetScenario(String name, String description, Predicate<MineSim> when) {
      Scenario mixed = mixed();
      return new Scenario(name, description, mixed.seed(), THREE_MINUTES, seed -> {
         Scenario.Layout layout = mixed.builder().apply(seed);
         List<MineSim.SimEvent> events = new ArrayList<>(layout.events());
         events.add(sim -> {
            if (sim.tickNumber() >= 300 && when.test(sim)) {
               sim.metrics.log().add((sim.tickNumber() + 1) + " server reset the mine");
               sim.resetMine(MIXED_TOP);
               return true;
            }
            return false;
         });
         return new Scenario.Layout(layout.world(), layout.spawn(), layout.yaw(), events, layout.refill());
      });
   }

   /**
    * (g) The headline benchmark: a realistic, half-mined prison mine. A 41 x 41 box (x, z 6..46),
    * y 10..25, 70% stone / 30% cobblestone, with 215 coal veins of 2 to 8 blocks (about 4% coal),
    * in a bedrock shell. A mine reset refills the whole box. A pit of radius 13 around (26, 26) is already dug out: its floor is at
    * y 15 (stood on at 16) in the middle and y 16 on the outer ring past radius 9, with twelve
    * 2 x 2 bumps one block up and six dips one block down, so the floor is uneven but walkable with
    * jumps. The pit walls stand nine to ten blocks high with coal showing in them. Three bedrock
    * pillars and a short bedrock wall stand in the pit. The player starts in the middle of the pit
    * floor (26.5, 16, 26.5). Five simulated minutes.
    */
   public static Scenario mixed() {
      return new Scenario("mixed", "half-mined prison mine, veins of 2-8, uneven floor, bedrock", 707L, FIVE_MINUTES, seed -> {
         Random random = new Random(seed);
         SimWorld world = newWorld();
         box(world, 5, 9, 5, 47, 26, 47, BEDROCK);
         box(world, 6, 10, 6, 46, 26, 46, AIR);
         fillFiller(world, random, 6, 10, 6, 46, 25, 46, 0.70);
         veins(world, random, 215, 6, 10, 6, 46, 25, 46, (x, y, z) -> true);
         int[][] floor = new int[47][47];
         for (int x = 6; x <= 46; x++) {
            for (int z = 6; z <= 46; z++) {
               double r = Math.hypot(x - 26, z - 26);
               floor[x][z] = r <= 13.0 ? (r > 9.0 ? 16 : 15) : 99;
            }
         }
         for (int i = 0; i < 18; i++) {
            int x = 15 + random.nextInt(22);
            int z = 15 + random.nextInt(22);
            if (Math.abs(x - 26) <= 2 && Math.abs(z - 26) <= 2) {
               continue;
            }
            int change = i < 12 ? 1 : -1;
            for (int dx = 0; dx <= 1; dx++) {
               for (int dz = 0; dz <= 1; dz++) {
                  if (floor[x + dx][z + dz] != 99) {
                     floor[x + dx][z + dz] += change;
                  }
               }
            }
         }
         for (int i = 0; i < 3; i++) {
            int x;
            int z;
            do {
               x = 17 + random.nextInt(19);
               z = 17 + random.nextInt(19);
            } while (Math.abs(x - 26) <= 2 && Math.abs(z - 26) <= 2);
            box(world, x, 10, z, x, 25, z, BEDROCK);
         }
         int wallX = 19 + random.nextInt(4);
         int wallZ = 30 + random.nextInt(3);
         for (int x = wallX; x < wallX + 4; x++) {
            box(world, x, 10, wallZ, x, Math.min(25, floor[x][wallZ] + 3), wallZ, BEDROCK);
         }
         // A reset refills the whole box (the bedrock stays).
         BlockState[] refill = world.snapshot();
         for (int x = 6; x <= 46; x++) {
            for (int z = 6; z <= 46; z++) {
               if (floor[x][z] != 99) {
                  for (int y = floor[x][z] + 1; y <= 25; y++) {
                     if (world.get(x, y, z) != BEDROCK) {
                        world.put(x, y, z, AIR);
                     }
                  }
               }
            }
         }
         return new Scenario.Layout(world, new Vec3(26.5, floor[26][26] + 1.0, 26.5), 0.0F, List.of(), refill);
      });
   }

   // ---------------------------------------------------------------- Building blocks

   static SimWorld newWorld() {
      return new SimWorld(56, 40, 56, MineSim.WIDTH / 2.0, MineSim.HEIGHT);
   }

   /** The box of (b) and (c): filler x, z 8..32, y 10..20 in a bedrock shell (floor y 9, walls at 7 and 33). */
   static void solidBox(SimWorld world, Random random, double stoneShare) {
      box(world, 7, 9, 7, 33, 20, 33, BEDROCK);
      fillFiller(world, random, 8, 10, 8, 32, 20, 32, stoneShare);
   }

   static void box(SimWorld world, int x0, int y0, int z0, int x1, int y1, int z1, BlockState state) {
      for (int x = x0; x <= x1; x++) {
         for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
               world.put(x, y, z, state);
            }
         }
      }
   }

   static void fillFiller(SimWorld world, Random random, int x0, int y0, int z0, int x1, int y1, int z1, double stoneShare) {
      for (int x = x0; x <= x1; x++) {
         for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
               world.put(x, y, z, filler(random, stoneShare));
            }
         }
      }
   }

   static BlockState filler(Random random, double stoneShare) {
      return random.nextDouble() < stoneShare ? STONE : COBBLE;
   }

   interface Where {
      boolean ok(int x, int y, int z);
   }

   /**
    * {@code count} coal veins of 2 to 8 blocks: each starts at a random filler block in the box
    * where {@code where} allows, then steps to random neighbours, turning filler into coal.
    */
   static void veins(SimWorld world, Random random, int count, int x0, int y0, int z0, int x1, int y1, int z1, Where where) {
      int[][] steps = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
      for (int v = 0; v < count; v++) {
         int x = x0 + random.nextInt(x1 - x0 + 1);
         int y = y0 + random.nextInt(y1 - y0 + 1);
         int z = z0 + random.nextInt(z1 - z0 + 1);
         int length = 2 + random.nextInt(7);
         int placed = 0;
         for (int tries = 0; placed < length && tries < 40; tries++) {
            BlockState here = world.get(x, y, z);
            if ((here == STONE || here == COBBLE) && where.ok(x, y, z)) {
               world.put(x, y, z, COAL);
               placed++;
            }
            int[] s = steps[random.nextInt(6)];
            int nx = x + s[0];
            int ny = y + s[1];
            int nz = z + s[2];
            if (nx >= x0 && nx <= x1 && ny >= y0 && ny <= y1 && nz >= z0 && nz <= z1) {
               x = nx;
               y = ny;
               z = nz;
            }
         }
      }
   }
}
