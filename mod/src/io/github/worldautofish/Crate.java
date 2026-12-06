package io.github.worldautofish;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * The chained crate event: a crate rises from the water and is freed by hitting it with the
 * bobber (cast, reel in) once per chain.
 *
 * <p>The cast goes at the crate itself: its iron bars or chains first, else its wood. The
 * floating "Chains: 5/6" text only shows where the crate is; it is never what is cast at.
 */
final class Crate {
   private static final double SEARCH_RADIUS = 32.0;
   /** Entities seen this many ticks or less before the event started count as part of it. */
   private static final long NEW_ENTITY_TICKS = 100;

   private Crate() {
   }

   /**
    * What to cast at. {@code entity} is set when the bobber can hook it; {@code box} is the
    * crate's extent when it was found as a group of blocks or entities.
    */
   record Target(Vec3 point, Entity entity, BlockPos block, AABB box, Structure crate, String what) {
      Target(Vec3 point, Entity entity, BlockPos block, AABB box, String what) {
         this(point, entity, block, box, null, what);
      }

      boolean gone(ClientLevel level) {
         if (this.entity != null) {
            return this.entity.isRemoved() || !this.entity.isAlive();
         }
         return this.block != null && !notable(level.getBlockState(this.block));
      }
   }

   /** Yaw and pitch for a cast, and where the flight model says it lands. */
   record Aim(float yaw, float pitch, double error) {
   }

   /** Remembers when each nearby entity was first seen, to tell which ones came with the event. */
   static final class Watcher {
      private final Map<Integer, Long> firstSeen = new HashMap<>();
      private ClientLevel level;

      void scan(ClientLevel level, LocalPlayer player, long now) {
         if (level != this.level) {
            this.level = level;
            this.firstSeen.clear();
            now = Long.MIN_VALUE / 2; // whatever is there on arrival is not new
         }
         if (this.firstSeen.size() > 4000) {
            this.firstSeen.clear();
         }
         for (Entity entity : level.entitiesForRendering()) {
            if (entity.distanceToSqr(player) <= SEARCH_RADIUS * SEARCH_RADIUS * 4) {
               this.firstSeen.putIfAbsent(entity.getId(), now);
            }
         }
      }

      long firstSeen(Entity entity) {
         return this.firstSeen.getOrDefault(entity.getId(), Long.MAX_VALUE);
      }

      /** Forgets the level and everything seen in it (on leaving the world). */
      void reset() {
         this.level = null;
         this.firstSeen.clear();
      }
   }

   static boolean namedLikeCrate(Component name) {
      if (name == null) {
         return false;
      }
      String letters = letters(name.getString());
      return letters.contains("crate");
   }

   /** A floating text near the player showing the chain counter ("Chains: 5/6"), or null. */
   static Entity chainLabel(ClientLevel level, LocalPlayer player) {
      Entity best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      for (Entity entity : level.entitiesForRendering()) {
         if (entity == player || entity instanceof Player || entity.distanceToSqr(player) > 48.0 * 48.0) {
            continue;
         }
         if (BossBars.chains(textOf(entity)) != null && entity.distanceToSqr(player) < bestDistance) {
            bestDistance = entity.distanceToSqr(player);
            best = entity;
         }
      }
      return best;
   }

   /** The text an entity shows: a text display's text, or its name. */
   static String textOf(Entity entity) {
      if (entity instanceof Display.TextDisplay display) {
         return displayText(display);
      }
      Component name = entity.getCustomName();
      return name != null ? name.getString() : "";
   }

   /**
    * The crate, or null if nothing that looks like it is in range. Looked for in this order:
    * <ol>
    *   <li>the crate as blocks in the world, by the floating chain counter (or, without one, by
    *       the last bobber): its iron bars and chains, its chests and barrels, the wood joined to
    *       them, and whatever solid blocks the server placed there for the event;</li>
    *   <li>the crate as block or item displays by the counter;</li>
    *   <li>a group of entities that appeared when the event began;</li>
    *   <li>something the bobber can hook under the counter, or something named like a crate;</li>
    *   <li>a chest, barrel or chain block in the water.</li>
    * </ol>
    * The counter's own text, and any other floating text, is never the target.
    */
   static Target find(ClientLevel level, LocalPlayer player, Vec3 hint, Watcher watcher, long eventTick, long now, Entity label) {
      Vec3 near = label != null ? label.position() : hint;
      // 1. The crate as blocks. What the server placed from shortly before the event began (the
      //    counter can show up a while after the crate) counts as part of it, whatever it is made of.
      long seconds = Math.min(110L, Math.max(0L, (now - eventTick) / 20L) + 30L);
      Set<BlockPos> placed = new HashSet<>(CrateBlocks.recent(level, seconds));
      Structure crate = label != null
         ? structure(parts(level, placed), near, 10, 16, 6, 6.0, 0)
         : structure(parts(level, placed), near, 14, 6, 16, 14.0, 2);
      // 2. The crate as block or item displays by the counter.
      List<Vec3> shown = new ArrayList<>();
      if (label != null) {
         for (Entity entity : level.entitiesForRendering()) {
            if (entity instanceof Display && !(entity instanceof Display.TextDisplay) && entity.isAlive()
               && Math.hypot(entity.getX() - label.getX(), entity.getZ() - label.getZ()) <= 10.0
               && entity.getY() <= label.getY() + 6.0 && entity.getY() >= label.getY() - 16.0) {
               shown.add(entity.position());
            }
         }
      }
      AABB displays = biggestGroup(shown, near, 1);
      // Bars, chains or blocks placed for the event are the crate for sure (rank 2 and up). Plain wood
      // by the counter is the crate only right under it, and only when no displays make up a crate there.
      if (crate != null && (crate.rank() >= 2 || displays == null && crate.near() <= 3.0)) {
         AABB box = crate.box();
         return new Target(box.getCenter(), null, null, box, crate,
            "crate of " + crate.parts().size() + " blocks, " + crate.bars().size() + " of them bars or chains");
      }
      if (displays != null) {
         Entity hookable = hookableIn(level, player, displays.inflate(1.5));
         if (hookable != null) {
            return new Target(hookable.getBoundingBox().getCenter(), hookable, null, displays.inflate(1.0), "the crate's hit box, among its displays");
         }
         Vec3 middle = displays.getCenter();
         return new Target(new Vec3(middle.x, Math.max(middle.y, waterAbove(level, middle).y), middle.z), null, null, displays.inflate(1.0),
            "crate of " + shown.size() + " displays");
      }
      // 3. Entities that appeared when the event began (not floating text: that is the counter and its lines).
      List<Vec3> fresh = new ArrayList<>();
      for (Entity entity : level.entitiesForRendering()) {
         if (ignored(entity, player) || entity == label || isFloatingText(entity) || watcher.firstSeen(entity) < eventTick - NEW_ENTITY_TICKS) {
            continue;
         }
         fresh.add(entity.position());
      }
      AABB entityGroup = biggestGroup(fresh, near, 3);
      if (entityGroup != null) {
         Entity hookable = hookableIn(level, player, entityGroup.inflate(1.0));
         return boxTarget(level, player, entityGroup.inflate(0.5, 0.5, 0.5).expandTowards(0.0, 1.0, 0.0), hookable, "entities that appeared for the event");
      }
      // 4. Right under the floating counter, or something named like a crate.
      if (label != null) {
         Entity body = hittableNear(level, player, label);
         return body != null ? target(level, body, "under the chain counter") : new Target(waterAbove(level, label.position().add(0.0, -3.0, 0.0)), null, null, null, "the water under the chain counter");
      }
      Entity named = null;
      double namedScore = Double.POSITIVE_INFINITY;
      for (Entity entity : level.entitiesForRendering()) {
         if (ignored(entity, player)) {
            continue;
         }
         if (namedLikeCrate(entity.getCustomName()) || textLikeCrate(entity)) {
            double score = entity.position().distanceTo(hint);
            if (score < namedScore) {
               namedScore = score;
               named = entity;
            }
         }
      }
      if (named != null) {
         if (!isFloatingText(named)) {
            return target(level, named, "named " + describe(named));
         }
         // A floating name: the crate is by it, and the name itself is not what to cast at.
         Structure by = structure(parts(level, placed), named.position(), 10, 16, 6, 6.0, 0);
         if (by != null && (by.rank() >= 2 || by.near() <= 3.0)) {
            return new Target(by.box().getCenter(), null, null, by.box(), by, "crate of " + by.parts().size() + " blocks by its name");
         }
         Entity body = hittableNear(level, player, named);
         return body != null ? target(level, body, "under " + describe(named))
            : new Target(waterAbove(level, named.position().add(0.0, -3.0, 0.0)), null, null, null, "the water under " + describe(named));
      }
      // 5. A chest, barrel or chain block in the water.
      BlockPos block = blockNear(level, hint);
      if (block != null) {
         Vec3 top = Vec3.atCenterOf(block).add(0.0, 0.5, 0.0);
         return new Target(waterAbove(level, top), null, block, null, "block " + BuiltInRegistries.BLOCK.getKey(level.getBlockState(block).getBlock()));
      }
      return null;
   }

   /** Something in this space that the bobber can hook and that is not floating text. */
   private static Entity hookableIn(ClientLevel level, LocalPlayer player, AABB space) {
      Entity hookable = null;
      for (Entity entity : level.getEntities(player, space, e -> !ignored(e, player) && e.isPickable() && !(e instanceof Display) && !isFloatingText(e))) {
         hookable = entity;
      }
      return hookable;
   }

   // ---------------------------------------------------------------- The crate as blocks

   /** What a block is to someone looking for the crate. */
   static final int PART_NONE = 0;
   /** Wood, or any other solid block the server placed for the event. */
   static final int PART_BODY = 1;
   /** A chest, barrel or the like. */
   static final int PART_BOX = 2;
   /** Iron bars or chains: the crate's chains. */
   static final int PART_BARS = 3;
   /** Added to the kind of a block the server placed for the event. */
   static final int PART_PLACED = 8;

   interface Parts {
      /** The kind of the block at a position (one of the PART values, plus PART_PLACED), 0 for anything that is no part of a crate. */
      int kind(int x, int y, int z);
   }

   /** A crate built of blocks: every block of it, and which of them are its bars or chains. */
   record Structure(List<BlockPos> parts, Set<BlockPos> bars, Set<BlockPos> all, AABB box, int rank, double near) {
      /** Whether a point (where the bobber came to rest) is on or right by the crate. */
      boolean touches(Vec3 point) {
         for (BlockPos part : this.parts) {
            double dx = Math.max(0.0, Math.max(part.getX() - point.x, point.x - (part.getX() + 1.0)));
            double dy = Math.max(0.0, Math.max(part.getY() - point.y, point.y - (part.getY() + 1.0)));
            double dz = Math.max(0.0, Math.max(part.getZ() - point.z, point.z - (part.getZ() + 1.0)));
            if (dx * dx + dy * dy + dz * dz <= 0.6 * 0.6) {
               return true;
            }
         }
         return false;
      }
   }

   /** What a block of this id is to the crate, by its name alone. */
   static int partKind(String id) {
      if (id.endsWith("bars") || id.contains("chain") && !id.contains("command")) {
         return PART_BARS;
      }
      if (id.contains("chest") || id.contains("barrel") || id.contains("crate") || id.contains("shulker_box")) {
         return PART_BOX;
      }
      if (id.contains("planks") || id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_stem") || id.endsWith("_hyphae")
         || id.contains("trapdoor") || id.contains("fence") || id.equals("bamboo_block") || id.equals("bamboo_mosaic")
         || id.equals("composter") || id.equals("ladder") || id.contains("bookshelf")) {
         return PART_BODY;
      }
      for (String wood : WOODS) {
         if (id.startsWith(wood) && (id.endsWith("_slab") || id.endsWith("_stairs") || id.endsWith("_door") || id.endsWith("_sign"))) {
            return PART_BODY;
         }
      }
      return PART_NONE;
   }

   private static final String[] WOODS = new String[]{"oak_", "spruce_", "birch_", "jungle_", "acacia_", "dark_oak_", "mangrove_", "cherry_",
      "pale_oak_", "bamboo_", "crimson_", "warped_", "stripped_"};

   /** The kind of each block, worked out once (the scan looks at thousands of blocks a time). */
   private static final Map<net.minecraft.world.level.block.Block, Integer> KINDS = new java.util.IdentityHashMap<>();

   private static int partKind(BlockState state) {
      if (state.isAir()) {
         return PART_NONE;
      }
      Integer known = KINDS.get(state.getBlock());
      if (known != null) {
         return known;
      }
      int kind;
      if (state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) {
         kind = PART_NONE;
      } else if (state.is(BlockTags.BARS) || state.is(BlockTags.CHAINS)) {
         kind = PART_BARS;
      } else {
         kind = partKind(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath());
         if (kind == PART_NONE && (state.is(BlockTags.PLANKS) || state.is(BlockTags.LOGS) || state.is(BlockTags.WOODEN_SLABS) || state.is(BlockTags.WOODEN_STAIRS)
            || state.is(BlockTags.WOODEN_FENCES) || state.is(BlockTags.FENCE_GATES) || state.is(BlockTags.WOODEN_TRAPDOORS))) {
            kind = PART_BODY;
         }
      }
      KINDS.put(state.getBlock(), kind);
      return kind;
   }

   /** The blocks of the world as parts of a crate; solid blocks the server placed lately count whatever they are. */
   static Parts parts(ClientLevel level, Set<BlockPos> placed) {
      BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
      return (x, y, z) -> {
         if (y < level.getMinY() || !level.hasChunk(x >> 4, z >> 4)) {
            return PART_NONE;
         }
         pos.set(x, y, z);
         BlockState state = level.getBlockState(pos);
         int kind = partKind(state);
         if (placed.contains(pos)) {
            if (kind == PART_NONE && !state.getCollisionShape(level, pos).isEmpty()) {
               kind = PART_BODY;
            }
            if (kind != PART_NONE) {
               kind |= PART_PLACED;
            }
         }
         return kind;
      };
   }

   /**
    * The crate built of blocks nearest to {@code anchor} (the floating counter, or the last
    * bobber): the bars, chains, boxes and wood that hang together there, with the blocks the
    * server placed for the event. Looked for {@code radius} blocks around the anchor and from
    * {@code below} blocks under it to {@code above} over it; its nearest block has to be within
    * {@code reach} blocks (sideways) of the anchor. How sure it is that a group is the crate is
    * its rank: 4 with bars or chains among blocks the server placed for the event, 3 with bars or
    * chains, 2 with placed blocks, 1 for a box with wood, 0 for a pile of wood; groups under
    * {@code minRank} are left out. Null when there is none.
    */
   static Structure structure(Parts world, Vec3 anchor, int radius, int below, int above, double reach, int minRank) {
      int ax = Mth.floor(anchor.x);
      int ay = Mth.floor(anchor.y);
      int az = Mth.floor(anchor.z);
      Map<BlockPos, Integer> kinds = new HashMap<>();
      for (int x = ax - radius; x <= ax + radius; x++) {
         for (int z = az - radius; z <= az + radius; z++) {
            for (int y = ay - below; y <= ay + above; y++) {
               int kind = world.kind(x, y, z);
               if (kind != PART_NONE) {
                  kinds.put(new BlockPos(x, y, z), kind);
               }
            }
         }
      }
      if (kinds.size() > 4000) {
         // So much wood that this is a town or a forest: go by the bars, the boxes and the placed blocks alone.
         kinds.values().removeIf(kind -> kind == PART_BODY);
      }
      if (kinds.isEmpty()) {
         return null;
      }
      Set<BlockPos> seen = new HashSet<>();
      Structure best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      int bestRank = -1;
      for (BlockPos start : kinds.keySet()) {
         if (seen.contains(start)) {
            continue;
         }
         // One group of parts that touch (corners count).
         List<BlockPos> group = new ArrayList<>();
         Set<BlockPos> bars = new HashSet<>();
         ArrayDeque<BlockPos> queue = new ArrayDeque<>();
         queue.add(start);
         seen.add(start);
         int placed = 0;
         boolean box = false;
         double distance = Double.POSITIVE_INFINITY;
         double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
         double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
         while (!queue.isEmpty()) {
            BlockPos at = queue.poll();
            int kind = kinds.get(at);
            group.add(at);
            placed += (kind & PART_PLACED) != 0 ? 1 : 0;
            box |= (kind & 7) == PART_BOX;
            if ((kind & 7) == PART_BARS) {
               bars.add(at);
            }
            distance = Math.min(distance, Math.hypot(at.getX() + 0.5 - anchor.x, at.getZ() + 0.5 - anchor.z));
            minX = Math.min(minX, at.getX()); minY = Math.min(minY, at.getY()); minZ = Math.min(minZ, at.getZ());
            maxX = Math.max(maxX, at.getX() + 1.0); maxY = Math.max(maxY, at.getY() + 1.0); maxZ = Math.max(maxZ, at.getZ() + 1.0);
            for (int dx = -1; dx <= 1; dx++) {
               for (int dy = -1; dy <= 1; dy++) {
                  for (int dz = -1; dz <= 1; dz++) {
                     BlockPos next = at.offset(dx, dy, dz);
                     if (kinds.containsKey(next) && seen.add(next)) {
                        queue.add(next);
                     }
                  }
               }
            }
         }
         // A crate has chains (bars), or was placed for the event, or is a box with wood around it;
         // loose wood alone has to be a fair pile of it.
         int rank = !bars.isEmpty() ? (placed >= 3 ? 4 : 3) : placed >= 3 ? 2 : box && group.size() >= 2 ? 1 : group.size() >= 6 ? 0 : -1;
         if (rank < minRank || distance > reach) {
            continue;
         }
         if (rank > bestRank || rank == bestRank && distance < bestDistance) {
            bestRank = rank;
            bestDistance = distance;
            best = new Structure(group, bars, new HashSet<>(group), new AABB(minX, minY, minZ, maxX, maxY, maxZ), rank, distance);
         }
      }
      return best;
   }

   /** The block a cast at these angles runs into, or null when it comes down in the water or flies on. */
   interface Flight {
      BlockPos hit(float yaw, float pitch);
   }

   /** A cast that was checked to run into the crate: the angles, the block aimed at and the block it runs into. */
   record Shot(Aim aim, BlockPos block, BlockPos hit) {
   }

   /**
    * The cast to make at a crate built of blocks: at its middle bars or chains first (the middle
    * chain is the one that goes last, so hits there count most reliably; then the bars nearest
    * the middle), then at its boxes, then at the rest of it. Each cast is followed through the air and taken
    * only if what it runs into is the crate. Blocks in {@code skip} (aimed at before, and missed)
    * are left out. Null when no cast from here reaches the crate.
    */
   static Shot shot(Structure crate, Vec3 feet, double eyeHeight, Flight flight, Set<BlockPos> skip, Parts world) {
      Vec3 eye = feet.add(0.0, eyeHeight, 0.0);
      List<BlockPos> order = new ArrayList<>();
      for (int wanted : new int[]{PART_BARS, PART_BOX, PART_BODY}) {
         List<BlockPos> some = new ArrayList<>();
         for (BlockPos part : crate.parts()) {
            int kind = crate.bars().contains(part) ? PART_BARS : world.kind(part.getX(), part.getY(), part.getZ()) & 7;
            if ((kind == wanted || wanted == PART_BODY && kind != PART_BARS && kind != PART_BOX) && !skip.contains(part)) {
               some.add(part);
            }
         }
         if (wanted == PART_BARS && !some.isEmpty()) {
            Vec3 middle = middleOf(crate.bars().isEmpty() ? some : crate.bars());
            some.sort((a, b) -> {
               int c = Double.compare(sideways(a, middle), sideways(b, middle));
               if (c != 0) {
                  return c;
               }
               c = Double.compare(Math.abs(a.getY() + 0.5 - middle.y), Math.abs(b.getY() + 0.5 - middle.y));
               return c != 0 ? c : Double.compare(Vec3.atCenterOf(a).distanceToSqr(eye), Vec3.atCenterOf(b).distanceToSqr(eye));
            });
         } else {
            some.sort((a, b) -> Double.compare(Vec3.atCenterOf(a).distanceToSqr(eye), Vec3.atCenterOf(b).distanceToSqr(eye)));
         }
         order.addAll(some.subList(0, Math.min(some.size(), 24)));
      }
      Map<Double, double[]> reaches = new HashMap<>();
      // First a throw that really lands on the middle chain (a side chain in the way does not count).
      if (!crate.bars().isEmpty()) {
         Vec3 middle = middleOf(crate.bars());
         double nearest = Double.POSITIVE_INFINITY;
         for (BlockPos bar : crate.bars()) {
            nearest = Math.min(nearest, sideways(bar, middle));
         }
         for (BlockPos block : order) {
            if (!crate.bars().contains(block) || sideways(block, middle) > nearest) {
               continue;
            }
            for (Aim aim : aims(feet, eyeHeight, Vec3.atCenterOf(block), reaches)) {
               BlockPos hit = flight.hit(aim.yaw(), aim.pitch());
               if (hit != null && crate.bars().contains(hit) && sideways(hit, middle) <= nearest) {
                  return new Shot(aim, block, hit);
               }
            }
         }
      }
      for (BlockPos block : order) {
         Vec3 point = Vec3.atCenterOf(block);
         for (Aim aim : aims(feet, eyeHeight, point, reaches)) {
            BlockPos hit = flight.hit(aim.yaw(), aim.pitch());
            if (hit != null && crate.all().contains(hit)) {
               return new Shot(aim, block, hit);
            }
         }
      }
      return null;
   }

   /** The middle of some blocks (the average of their centres). */
   static Vec3 middleOf(java.util.Collection<BlockPos> blocks) {
      double x = 0.0;
      double y = 0.0;
      double z = 0.0;
      for (BlockPos b : blocks) {
         x += b.getX() + 0.5;
         y += b.getY() + 0.5;
         z += b.getZ() + 0.5;
      }
      int n = Math.max(1, blocks.size());
      return new Vec3(x / n, y / n, z / n);
   }

   /** Distance sideways (ignoring height) from a block's centre to a point, rounded to a quarter block so equal columns tie. */
   private static double sideways(BlockPos block, Vec3 point) {
      double dx = block.getX() + 0.5 - point.x;
      double dz = block.getZ() + 0.5 - point.z;
      return Math.round(Math.sqrt(dx * dx + dz * dz) * 4.0) / 4.0;
   }

   /** Follows a cast from the player through the world, the way the game moves a bobber. */
   static Flight flight(ClientLevel level, LocalPlayer player, Vec3 feet, double eyeHeight) {
      return (yaw, pitch) -> {
         double radians = Math.toRadians(yaw);
         double dirX = -Math.sin(radians);
         double dirZ = Math.cos(radians);
         // The bobber is a quarter of a block wide: follow its middle and both of its sides.
         double[] sides = new double[]{0.0, 0.125, -0.125};
         double[] state = launch(feet.y + eyeHeight, pitch);
         double s = state[0];
         double y = state[1];
         double vs = state[2];
         double vy = state[3];
         double lastS = s;
         double lastY = y;
         for (int tick = 0; tick < 200; tick++) {
            vy -= 0.03;
            s += vs;
            y += vy;
            vs *= 0.92;
            vy *= 0.92;
            BlockPos nearest = null;
            double nearestDistance = Double.POSITIVE_INFINITY;
            for (double side : sides) {
               double ox = dirZ * side;
               double oz = -dirX * side;
               Vec3 from = new Vec3(feet.x + dirX * lastS + ox, lastY, feet.z + dirZ * lastS + oz);
               Vec3 to = new Vec3(feet.x + dirX * s + ox, y, feet.z + dirZ * s + oz);
               BlockHitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
               if (hit.getType() != HitResult.Type.MISS) {
                  double distance = hit.getLocation().distanceToSqr(from);
                  if (distance < nearestDistance) {
                     nearestDistance = distance;
                     nearest = hit.getBlockPos().immutable();
                  }
               }
            }
            if (nearest != null) {
               return nearest;
            }
            if (level.getFluidState(BlockPos.containing(feet.x + dirX * s, y, feet.z + dirZ * s)).is(FluidTags.WATER)) {
               return null;
            }
            lastS = s;
            lastY = y;
         }
         return null;
      };
   }

   private static boolean ignored(Entity entity, LocalPlayer player) {
      return entity == player || entity instanceof Player || entity instanceof Projectile || entity instanceof ItemEntity
         || entity instanceof ExperienceOrb || !entity.isAlive() || entity.distanceToSqr(player) > SEARCH_RADIUS * SEARCH_RADIUS
         || Pinkfin.named(entity);
   }

   /**
    * Splits points into groups (points within 2.5 blocks of each other join up) and returns the
    * extent of the biggest group with at least {@code minimum} points; ties go to the group
    * nearest {@code near}.
    */
   static AABB biggestGroup(List<Vec3> points, Vec3 near, int minimum) {
      return biggestGroup(points, near, minimum, box -> true);
   }

   /** As {@link #biggestGroup(List, Vec3, int)}, counting only groups whose extent {@code accept} takes. */
   static AABB biggestGroup(List<Vec3> points, Vec3 near, int minimum, java.util.function.Predicate<AABB> accept) {
      int count = Math.min(points.size(), 3000);
      int[] group = new int[count];
      java.util.Arrays.fill(group, -1);
      AABB best = null;
      int bestSize = 0;
      double bestDistance = Double.POSITIVE_INFINITY;
      int groups = 0;
      for (int i = 0; i < count; i++) {
         if (group[i] >= 0) {
            continue;
         }
         int id = groups++;
         java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
         queue.add(i);
         group[i] = id;
         int size = 0;
         double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
         double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
         while (!queue.isEmpty()) {
            int a = queue.poll();
            Vec3 p = points.get(a);
            size++;
            minX = Math.min(minX, p.x); minY = Math.min(minY, p.y); minZ = Math.min(minZ, p.z);
            maxX = Math.max(maxX, p.x); maxY = Math.max(maxY, p.y); maxZ = Math.max(maxZ, p.z);
            for (int b = 0; b < count; b++) {
               if (group[b] < 0 && points.get(b).distanceToSqr(p) <= 2.5 * 2.5) {
                  group[b] = id;
                  queue.add(b);
               }
            }
         }
         if (size < minimum) {
            continue;
         }
         AABB box = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
         if (!accept.test(box)) {
            continue;
         }
         double distance = box.getCenter().distanceTo(near);
         if (size > bestSize * 1.5 || size * 1.5 >= bestSize && distance < bestDistance) {
            best = box;
            bestSize = size;
            bestDistance = distance;
         }
      }
      return best;
   }

   /**
    * Whether there is water in, under or right beside a group of blocks. The extent is built from
    * block centres, so one block out on each side covers the blocks around and under the group.
    */
   private static boolean touchesWater(ClientLevel level, AABB box) {
      BlockPos from = BlockPos.containing(box.minX - 1.0, box.minY - 1.0, box.minZ - 1.0);
      BlockPos to = BlockPos.containing(box.maxX + 1.0, box.maxY + 1.0, box.maxZ + 1.0);
      for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
         if (level.getFluidState(pos).is(FluidTags.WATER)) {
            return true;
         }
      }
      return false;
   }

   /**
    * Aims at the top of a crate, at the point of it nearest the player (but well inside its
    * edge), so a big crate is reachable even when its middle is out of casting range.
    */
   private static Target boxTarget(ClientLevel level, LocalPlayer player, AABB box, Entity hookable, String what) {
      if (hookable != null) {
         return new Target(hookable.getBoundingBox().getCenter(), hookable, null, box, what);
      }
      return new Target(nearestTop(level, player, box), null, null, box, what);
   }

   /** The point on top of a box nearest the player, but well inside its edge. */
   static Vec3 nearestTop(ClientLevel level, LocalPlayer player, AABB box) {
      double insetX = Math.min(1.0, box.getXsize() / 2.0);
      double insetZ = Math.min(1.0, box.getZsize() / 2.0);
      double x = Mth.clamp(player.getX(), box.minX + insetX, box.maxX - insetX);
      double z = Mth.clamp(player.getZ(), box.minZ + insetZ, box.maxZ - insetZ);
      Vec3 water = waterAbove(level, new Vec3(x, box.maxY, z));
      return new Vec3(x, Math.max(box.maxY, water.y), z);
   }

   private static Target target(ClientLevel level, Entity entity, String what) {
      if (entity.isPickable() && !(entity instanceof Display)) {
         return new Target(entity.getBoundingBox().getCenter(), entity, null, null, what);
      }
      // The bobber cannot hook it: land the bobber on the water right over it.
      return new Target(waterAbove(level, entity.getBoundingBox().getCenter()), entity, null, null, what);
   }

   private static boolean textLikeCrate(Entity entity) {
      return entity instanceof Display.TextDisplay text && letters(displayText(text)).contains("crate");
   }

   private static String displayText(Display.TextDisplay display) {
      Display.TextDisplay.TextRenderState state = display.textRenderState();
      return state == null ? "" : state.text().getString();
   }

   /** Text hanging in the air: a text display, a named armour stand, or anything showing the chain counter. */
   private static boolean isFloatingText(Entity entity) {
      return entity instanceof Display.TextDisplay || entity instanceof ArmorStand && (entity.hasCustomName() || !entity.isPickable())
         || BossBars.chains(textOf(entity)) != null;
   }

   /** Something the bobber can hook close under a floating name. */
   private static Entity hittableNear(ClientLevel level, LocalPlayer player, Entity label) {
      AABB area = label.getBoundingBox().inflate(2.5, 5.0, 2.5);
      Entity best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      for (Entity entity : level.getEntities(label, area, e -> e != player && !(e instanceof Player) && e.isPickable() && e.isAlive() && !isFloatingText(e))) {
         double distance = entity.distanceToSqr(label);
         if (distance < bestDistance) {
            bestDistance = distance;
            best = entity;
         }
      }
      return best;
   }

   /** A chest, barrel or chain in or right next to water near the hint. */
   private static BlockPos blockNear(ClientLevel level, Vec3 hint) {
      BlockPos center = BlockPos.containing(hint);
      BlockPos best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      for (BlockPos pos : BlockPos.betweenClosed(center.offset(-12, -8, -12), center.offset(12, 3, 12))) {
         BlockState state = level.getBlockState(pos);
         if (!notable(state) || !wet(level, pos)) {
            continue;
         }
         double distance = Vec3.atCenterOf(pos).distanceToSqr(hint);
         if (distance < bestDistance) {
            bestDistance = distance;
            best = pos.immutable();
         }
      }
      return best;
   }

   private static boolean notable(BlockState state) {
      String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
      return id.contains("chest") || id.contains("barrel") || id.contains("chain") || id.contains("crate");
   }

   private static boolean wet(ClientLevel level, BlockPos pos) {
      if (level.getFluidState(pos).is(FluidTags.WATER) || level.getFluidState(pos.above()).is(FluidTags.WATER)) {
         return true;
      }
      for (BlockPos side : new BlockPos[]{pos.north(), pos.south(), pos.east(), pos.west()}) {
         if (level.getFluidState(side).is(FluidTags.WATER)) {
            return true;
         }
      }
      return false;
   }

   /** The water surface straight above or at a point, or the point itself when there is no water. */
   private static Vec3 waterAbove(ClientLevel level, Vec3 point) {
      int x = Mth.floor(point.x);
      int z = Mth.floor(point.z);
      int y0 = Mth.floor(point.y);
      for (int y = y0 + 6; y >= y0 - 3; y--) {
         BlockPos pos = new BlockPos(x, y, z);
         var fluid = level.getFluidState(pos);
         if (fluid.is(FluidTags.WATER) && !level.getFluidState(pos.above()).is(FluidTags.WATER)) {
            return new Vec3(point.x, y + fluid.getHeight(level, pos), point.z);
         }
      }
      return point;
   }

   // ---------------------------------------------------------------- Aiming a cast

   interface Clear {
      boolean between(Vec3 from, Vec3 to);
   }

   static Clear clear(ClientLevel level, LocalPlayer player, AABB crate) {
      AABB around = crate == null ? null : crate.inflate(1.0);
      return (from, to) -> {
         HitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
         return hit.getType() == HitResult.Type.MISS || around != null && around.contains(hit.getLocation());
      };
   }

   /**
    * The yaw and pitch that make the bobber come down on {@code target}, using the game's own
    * bobber flight (launch speed, gravity 0.03 and drag 0.92 per tick). A flat, direct throw is
    * preferred; a lob is used when something is in the way. Null when it is out of reach.
    */
   static Aim aim(Vec3 feet, double eyeHeight, Vec3 target, Clear clear) {
      double dx = target.x - feet.x;
      double dz = target.z - feet.z;
      double distance = Math.sqrt(dx * dx + dz * dz);
      float yaw = (float)Math.toDegrees(Math.atan2(-dx, dz));
      double eyeY = feet.y + eyeHeight;
      int count = 0;
      float[] pitches = new float[541];
      double[] reach = new double[541];
      for (float pitch = 85.0F; pitch >= -50.0F; pitch -= 0.25F) {
         pitches[count] = pitch;
         reach[count++] = landing(eyeY, pitch, target.y);
      }
      int farthest = 0;
      for (int i = 1; i < count; i++) {
         if (reach[i] > reach[farthest]) {
            farthest = i;
         }
      }
      Aim direct = best(pitches, reach, 0, farthest, distance, yaw);
      Aim lob = best(pitches, reach, farthest, count - 1, distance, yaw);
      for (Aim aim : new Aim[]{direct, lob}) {
         if (aim != null && Math.abs(aim.error()) <= 0.35 && flightClear(feet, eyeY, yaw, aim.pitch(), target, distance, clear)) {
            return aim;
         }
      }
      return null;
   }

   /**
    * Every way to throw the bobber through {@code target}: the flat, direct throw first, then the
    * lob. Nothing is checked for being in the way. {@code reaches} keeps the flight tables per
    * target height between calls.
    */
   static List<Aim> aims(Vec3 feet, double eyeHeight, Vec3 target, Map<Double, double[]> reaches) {
      double dx = target.x - feet.x;
      double dz = target.z - feet.z;
      double distance = Math.sqrt(dx * dx + dz * dz);
      float yaw = (float)Math.toDegrees(Math.atan2(-dx, dz));
      double eyeY = feet.y + eyeHeight;
      double[] reach = reaches.computeIfAbsent(target.y, height -> {
         double[] table = new double[541];
         for (int i = 0; i < table.length; i++) {
            table[i] = landing(eyeY, 85.0F - i * 0.25F, height);
         }
         return table;
      });
      float[] pitches = new float[reach.length];
      int farthest = 0;
      for (int i = 0; i < reach.length; i++) {
         pitches[i] = 85.0F - i * 0.25F;
         if (reach[i] > reach[farthest] || !Double.isFinite(reach[farthest])) {
            farthest = i;
         }
      }
      List<Aim> out = new ArrayList<>(2);
      for (Aim aim : new Aim[]{best(pitches, reach, 0, farthest, distance, yaw), best(pitches, reach, farthest, reach.length - 1, distance, yaw)}) {
         if (aim != null && Math.abs(aim.error()) <= 0.35 && (out.isEmpty() || out.get(0).pitch() != aim.pitch())) {
            out.add(aim);
         }
      }
      return out;
   }

   private static Aim best(float[] pitches, double[] reach, int from, int to, double distance, float yaw) {
      Aim best = null;
      for (int i = from; i <= to; i++) {
         if (!Double.isFinite(reach[i])) {
            continue;
         }
         double error = reach[i] - distance;
         if (best == null || Math.abs(error) < Math.abs(best.error())) {
            best = new Aim(yaw, pitches[i], error);
         }
      }
      return best;
   }

   /** How far (blocks, sideways) the bobber has flown when it comes down to height {@code targetY}. */
   static double landing(double eyeY, float pitch, double targetY) {
      double[] state = launch(eyeY, pitch);
      double s = state[0];
      double y = state[1];
      double vs = state[2];
      double vy = state[3];
      for (int tick = 0; tick < 200; tick++) {
         double beforeS = s;
         double beforeY = y;
         vy -= 0.03;
         s += vs;
         y += vy;
         vs *= 0.92;
         vy *= 0.92;
         if (vy < 0.0 && beforeY >= targetY && y < targetY) {
            return beforeS + (s - beforeS) * (beforeY - targetY) / (beforeY - y);
         }
      }
      return Double.NaN;
   }

   /** Start (distance, height) and speed (sideways, up) of a bobber cast at this pitch. */
   private static double[] launch(double eyeY, float pitch) {
      double slope = Mth.clamp(-Math.tan(Math.toRadians(pitch)), -5.0, 5.0);
      double length = Math.sqrt(1.0 + slope * slope);
      double factor = 0.6 / length + 0.5;
      return new double[]{0.3, eyeY, factor, slope * factor};
   }

   private static boolean flightClear(Vec3 feet, double eyeY, float yaw, float pitch, Vec3 target, double distance, Clear clear) {
      double radians = Math.toRadians(yaw);
      double dirX = -Math.sin(radians);
      double dirZ = Math.cos(radians);
      double[] state = launch(eyeY, pitch);
      double s = state[0];
      double y = state[1];
      double vs = state[2];
      double vy = state[3];
      Vec3 last = new Vec3(feet.x + dirX * s, y, feet.z + dirZ * s);
      for (int tick = 0; tick < 200 && s < distance - 1.0; tick++) {
         vy -= 0.03;
         s += vs;
         y += vy;
         vs *= 0.92;
         vy *= 0.92;
         Vec3 next = new Vec3(feet.x + dirX * Math.min(s, distance - 1.0), y, feet.z + dirZ * Math.min(s, distance - 1.0));
         if (!clear.between(last, next)) {
            return false;
         }
         last = next;
         if (y < target.y - 1.0) {
            break;
         }
      }
      return true;
   }

   // ---------------------------------------------------------------- Report

   /** Writes what the mod could see of the event, so a failure can be looked into. */
   static Path writeReport(Path folder, ClientLevel level, LocalPlayer player, Vec3 hint, Watcher watcher, long eventTick, String chat, Target chosen, String outcome) {
      Entity counter = chainLabel(level, player);
      List<String> lines = new ArrayList<>();
      lines.add("World Autofish crate report, " + LocalDateTime.now());
      lines.add("Outcome: " + outcome);
      lines.add("Player at " + fmt(player.position()) + ", bobber/hint at " + fmt(hint));
      lines.add("Chat that started it: " + chat);
      lines.add("Boss bars and screen texts: " + BossBars.texts());
      lines.add("Chain counter floating in the world: " + (counter == null ? "none" : describe(counter) + " at " + fmt(counter.position())));
      lines.add("Chosen target: " + (chosen == null ? "none" : chosen.what() + " at " + fmt(chosen.point())));
      lines.add("");
      lines.add("Entities within " + (int)SEARCH_RADIUS + " blocks (type | name | position | hookable | ticks since event when first seen):");
      for (Entity entity : level.entitiesForRendering()) {
         if (entity == player || entity.distanceToSqr(player) > SEARCH_RADIUS * SEARCH_RADIUS) {
            continue;
         }
         long seen = watcher.firstSeen(entity);
         String text = entity instanceof Display.TextDisplay display ? " text=\"" + displayText(display) + "\"" : shows(entity);
         lines.add("  " + BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()) + " | " + entity.getDisplayName().getString() + text + " | " + fmt(entity.position())
            + " | " + entity.isPickable() + " | " + (seen == Long.MAX_VALUE ? "?" : seen < -1_000_000_000L ? "before" : String.valueOf(seen - eventTick)));
      }
      lines.add("");
      List<BlockPos> placed = CrateBlocks.recent(level, 60L);
      lines.add("Blocks the server placed in the last minute: " + placed.size());
      for (int i = 0; i < Math.min(placed.size(), 60); i++) {
         BlockPos pos = placed.get(i);
         lines.add("  " + BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()) + " at " + pos.toShortString());
      }
      lines.add("");
      lines.add("Chest/barrel/chain blocks near the hint:");
      BlockPos center = BlockPos.containing(hint);
      for (BlockPos pos : BlockPos.betweenClosed(center.offset(-12, -8, -12), center.offset(12, 3, 12))) {
         BlockState state = level.getBlockState(pos);
         if (notable(state)) {
            lines.add("  " + BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " at " + pos.toShortString() + (wet(level, pos) ? " (wet)" : ""));
         }
      }
      if (chosen != null && chosen.crate() != null) {
         lines.add("");
         Map<String, Integer> made = new java.util.TreeMap<>();
         for (BlockPos pos : chosen.crate().parts()) {
            made.merge(BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString(), 1, Integer::sum);
         }
         lines.add("The crate as blocks, " + chosen.crate().parts().size() + " of them (sureness " + chosen.crate().rank() + " of 4), from "
            + fmt(new Vec3(chosen.crate().box().minX, chosen.crate().box().minY, chosen.crate().box().minZ)) + " to "
            + fmt(new Vec3(chosen.crate().box().maxX, chosen.crate().box().maxY, chosen.crate().box().maxZ)) + ": " + made);
      }
      Path file = folder.resolve("world-autofish-crate-debug.txt");
      try {
         Files.createDirectories(folder);
         Files.write(file, lines, StandardCharsets.UTF_8);
      } catch (IOException e) {
         return null;
      }
      return file;
   }

   /** What a block or item display shows, for the report. */
   private static String shows(Entity entity) {
      if (entity instanceof Display.BlockDisplay block && block.blockRenderState() != null) {
         return " block=" + BuiltInRegistries.BLOCK.getKey(block.blockRenderState().blockState().getBlock());
      }
      if (entity instanceof Display.ItemDisplay item && item.itemRenderState() != null) {
         return " item=" + BuiltInRegistries.ITEM.getKey(item.itemRenderState().itemStack().getItem());
      }
      return "";
   }

   private static String describe(Entity entity) {
      return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getPath() + " \"" + entity.getDisplayName().getString() + "\"";
   }

   private static String fmt(Vec3 v) {
      return String.format("%.1f %.1f %.1f", v.x, v.y, v.z);
   }

   static String letters(String raw) {
      StringBuilder out = new StringBuilder();
      FishingMathGame.clean(raw).toLowerCase().codePoints().filter(Character::isLetter).forEach(out::appendCodePoint);
      return out.toString();
   }
}
