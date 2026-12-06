package io.github.worldautofish;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;

/**
 * Reads the island's name off its information sign: the floating text on every fishing island
 * that lists the island's perks, the fish caught only there and when the ship sails.
 *
 * <p>The name is the sign's top line. The sign is told apart from other floating text by the
 * headings it carries ("PERKS", "ONLY HERE", "Fishing here", "Ship sails in").
 */
final class IslandSign {
   /** Headings found on an island's sign and on little else. */
   private static final String[] MARKS = new String[]{"shipsails", "onlyhere", "fishinghere", "perks"};
   /** Lines of one sign float within this many blocks of each other, sideways and in height. */
   private static final double SIGN_WIDTH = 1.5;
   private static final double SIGN_HEIGHT = 8.0;
   private static final Pattern FORMATTING = Pattern.compile("(?i)§[0-9a-fk-orx]");

   /** One piece of floating text and where it floats. */
   record Label(double x, double y, double z, String text) {
   }

   private IslandSign() {
   }

   /** The name on the nearest island sign in sight, or null when there is none. */
   static String name(ClientLevel level, LocalPlayer player) {
      List<Label> labels = new ArrayList<>();
      for (Entity entity : level.entitiesForRendering()) {
         if (entity == player || !entity.isAlive()) {
            continue;
         }
         String text = null;
         if (entity instanceof Display.TextDisplay display) {
            Display.TextDisplay.TextRenderState state = display.textRenderState();
            text = state == null ? null : state.text().getString();
         } else if (entity instanceof ArmorStand) {
            Component name = entity.getCustomName();
            text = name == null ? null : name.getString();
         }
         if (text != null && !text.isBlank()) {
            labels.add(new Label(entity.getX(), entity.getY(), entity.getZ(), text));
         }
      }
      return name(labels, player.getX(), player.getZ());
   }

   /** The name on the sign nearest to (px, pz) among these floating texts, or null. */
   static String name(List<Label> labels, double px, double pz) {
      String best = null;
      double bestDistance = Double.POSITIVE_INFINITY;
      for (Label anchor : labels) {
         if (marks(anchor.text()) == 0) {
            continue;
         }
         double dx = anchor.x() - px;
         double dz = anchor.z() - pz;
         double distance = dx * dx + dz * dz;
         if (distance >= bestDistance) {
            continue;
         }
         String title = title(labels, anchor);
         if (title != null) {
            best = title;
            bestDistance = distance;
         }
      }
      return best;
   }

   /** Whether an island of this name is the void island. */
   static boolean saysVoid(String name) {
      return name != null && letters(name).contains("void");
   }

   /** The top line of the sign this text belongs to; null when it is not an island sign. */
   private static String title(List<Label> labels, Label anchor) {
      // The sign's lines, top to bottom: one text with line breaks, or one text per line stacked up.
      List<Label> parts = new ArrayList<>();
      for (Label label : labels) {
         if (Math.abs(label.x() - anchor.x()) <= SIGN_WIDTH && Math.abs(label.z() - anchor.z()) <= SIGN_WIDTH
            && Math.abs(label.y() - anchor.y()) <= SIGN_HEIGHT) {
            parts.add(label);
         }
      }
      parts.sort((a, b) -> Double.compare(b.y(), a.y()));
      StringBuilder all = new StringBuilder();
      String top = null;
      for (Label part : parts) {
         all.append(part.text()).append('\n');
         for (String line : part.text().split("\\R|\\\\n")) {
            if (top == null && letters(line).length() >= 3) {
               top = line;
            }
         }
      }
      // At least two of the headings, and a top line that is not one of them: an island sign, with its name on top.
      if (top == null || marks(all.toString()) < 2 || marks(top) > 0) {
         return null;
      }
      return tidy(top);
   }

   /** How many of the sign's headings this text has. */
   private static int marks(String text) {
      String letters = letters(text);
      int count = 0;
      for (String mark : MARKS) {
         if (letters.contains(mark)) {
            count++;
         }
      }
      return count;
   }

   /** The name as plain words: no colours, no symbols around it. */
   private static String tidy(String line) {
      String text = Normalizer.normalize(FORMATTING.matcher(line).replaceAll(""), Normalizer.Form.NFKC);
      StringBuilder out = new StringBuilder();
      text.codePoints().forEach(cp -> {
         if (Character.isLetterOrDigit(cp) || cp == '\'' || cp == '-') {
            out.appendCodePoint(cp);
         } else if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') {
            out.append(' ');
         }
      });
      String name = out.toString().trim();
      if (name.isEmpty()) {
         return null;
      }
      return name.length() > 40 ? name.substring(0, 40).trim() : name;
   }

   private static String letters(String raw) {
      StringBuilder out = new StringBuilder();
      FishingMathGame.clean(raw).codePoints().filter(Character::isLetter).forEach(out::appendCodePoint);
      return out.toString();
   }
}
