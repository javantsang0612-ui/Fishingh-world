package io.github.worldautofish;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the Fishing Math Game menu: a question item named like "8 + 6 = ?" and answer items
 * named with a number whose description says "Click if this is the answer."
 *
 * <p>Everything is read from the text alone, after removing colours, invisible characters and
 * spacing, so it does not depend on which items the server uses or how it styles the digits.
 */
final class FishingMathGame {
   private static final Logger LOGGER = LoggerFactory.getLogger("World Autofish");
   private static final int SAMPLE_RATE = 44100;
   private static final AudioFormat FORMAT = new AudioFormat(44100.0F, 16, 1, true, false);
   private static final Path MAC_AUDIO_PLAYER = Path.of("/usr/bin/afplay");
   private static final Path MAC_CHIME = Path.of("/System/Library/Sounds/Glass.aiff");
   private static final Pattern FORMATTING = Pattern.compile("(?i)§[0-9a-fk-orx]");
   private static final Pattern TIMES_LETTER = Pattern.compile("(?<=[0-9])x(?=[+-]?[0-9])");
   /** A sum like 8+6=? or 3+4*2=? (after cleaning). */
   private static final Pattern EQUATION = Pattern.compile("(-?[0-9]{1,9}(?:[-+*/]-?[0-9]{1,9})+)(?:=\\??|\\?)");
   private static final Pattern TOKEN = Pattern.compile("(?<=^|[-+*/])-?[0-9]+|[-+*/]");
   private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,18}");
   private static final String ANSWER_HINT = "clickifthisistheanswer";
   private AbstractContainerMenu notifiedMenu;

   boolean shouldNotify(AbstractContainerMenu menu, Inventory inventory) {
      if (menu == null) {
         this.reset();
         return false;
      } else if (this.notifiedMenu == menu) {
         return false;
      } else {
         int answers = 0;

         for (Slot slot : menu.slots) {
            if (slot.container != inventory && isAnswerBook(slot.getItem())) {
               if (++answers == 2) {
                  this.notifiedMenu = menu;
                  return true;
               }
            }
         }

         return false;
      }
   }

   void reset() {
      this.notifiedMenu = null;
   }

   /** The slot holding the correct answer, or null when the menu is not a math game or the answer is unclear. */
   static Slot correctChoice(AbstractContainerMenu menu, Inventory inventory) {
      Set<Long> questions = new HashSet<>();
      List<Slot> answers = new ArrayList<>();

      for (Slot slot : menu.slots) {
         if (slot.container == inventory || !slot.isActive() || slot.getItem().isEmpty()) {
            continue;
         }
         ItemStack stack = slot.getItem();
         if (isAnswerBook(stack)) {
            answers.add(slot);
            continue;
         }
         Long value = solve(stack.getHoverName().getString());
         if (value != null) {
            questions.add(value);
         }
         for (Component line : lore(stack)) {
            value = solve(line.getString());
            if (value != null) {
               questions.add(value);
            }
         }
      }

      if (questions.size() != 1 || answers.size() < 2) {
         return null;
      }
      long expected = questions.iterator().next();
      Slot match = null;
      for (Slot slot : answers) {
         Long value = answerValue(slot.getItem());
         if (value != null && value == expected) {
            if (match != null) {
               return null;
            }
            match = slot;
         }
      }
      return match;
   }

   /** Whether this menu looks like the math game, judged loosely, for the debug report. */
   static boolean looksLikeMathGame(AbstractContainerMenu menu, Inventory inventory) {
      for (Slot slot : menu.slots) {
         if (slot.container == inventory || slot.getItem().isEmpty()) {
            continue;
         }
         ItemStack stack = slot.getItem();
         if (clean(stack.getHoverName().getString()).contains("answer")) {
            return true;
         }
         for (Component line : lore(stack)) {
            if (clean(line.getString()).contains("answer")) {
               return true;
            }
         }
      }
      return false;
   }

   /**
    * Saves what the mod sees in this menu, so a menu it cannot solve can be fixed.
    *
    * @return the file written, or null if it could not be written
    */
   static Path writeDebugReport(Path folder, String title, AbstractContainerMenu menu, Inventory inventory) {
      StringBuilder out = new StringBuilder();
      out.append("World Autofish math game report\n");
      out.append("Menu title: ").append(describe(title)).append("\n\n");
      for (Slot slot : menu.slots) {
         if (slot.container == inventory || slot.getItem().isEmpty()) {
            continue;
         }
         ItemStack stack = slot.getItem();
         out.append("Slot ").append(slot.index).append(": ")
            .append(BuiltInRegistries.ITEM.getKey(stack.getItem())).append('\n');
         out.append("  name: ").append(describe(stack.getHoverName().getString())).append('\n');
         for (Component line : lore(stack)) {
            out.append("  lore: ").append(describe(line.getString())).append('\n');
         }
         out.append("  read as question: ").append(solve(stack.getHoverName().getString()))
            .append(", answer item: ").append(isAnswerBook(stack))
            .append(", answer value: ").append(answerValue(stack)).append('\n');
      }
      Path file = folder.resolve("world-autofish-mathgame-debug.txt");
      try {
         Files.writeString(file, out.toString(), StandardCharsets.UTF_8);
         return file;
      } catch (IOException | RuntimeException e) {
         LOGGER.warn("Could not write the math game report", e);
         return null;
      }
   }

   /** Text plus the code of every character that is not plain printable ASCII. */
   private static String describe(String text) {
      StringBuilder codes = new StringBuilder();
      text.codePoints().forEach(cp -> {
         if (cp < 0x20 || cp > 0x7e) {
            codes.append(String.format(" U+%04X", cp));
         }
      });
      return '"' + text + '"' + (codes.isEmpty() ? "" : "  [special characters:" + codes + "]") + "  [cleaned: \"" + clean(text) + "\"]";
   }

   static Long solve(String text) {
      Matcher matcher = EQUATION.matcher(clean(text));
      if (!matcher.find()) {
         return null;
      }
      return evaluate(matcher.group(1));
   }

   /** Evaluates numbers joined by + - * /, with * and / first. Returns null for an inexact division. */
   static Long evaluate(String expression) {
      List<String> tokens = new ArrayList<>();
      Matcher matcher = TOKEN.matcher(expression);
      int end = 0;
      while (matcher.find()) {
         if (matcher.start() != end) {
            return null;
         }
         tokens.add(matcher.group());
         end = matcher.end();
      }
      if (end != expression.length() || tokens.size() < 3 || tokens.size() % 2 == 0) {
         return null;
      }

      List<Long> terms = new ArrayList<>();
      List<Character> signs = new ArrayList<>();
      long current = Long.parseLong(tokens.get(0));
      for (int i = 1; i < tokens.size(); i += 2) {
         char op = tokens.get(i).charAt(0);
         long next = Long.parseLong(tokens.get(i + 1));
         switch (op) {
            case '*' -> current *= next;
            case '/' -> {
               if (next == 0 || current % next != 0) {
                  return null;
               }
               current /= next;
            }
            default -> {
               terms.add(current);
               signs.add(op);
               current = next;
            }
         }
      }
      terms.add(current);
      long total = terms.get(0);
      for (int i = 0; i < signs.size(); i++) {
         total = signs.get(i) == '+' ? total + terms.get(i + 1) : total - terms.get(i + 1);
      }
      return total;
   }

   /** The number on an answer item: its name when that is only a number, or else the one number in it. */
   static Long answerValue(ItemStack stack) {
      String name = clean(stack.getHoverName().getString());
      if (NUMBER.matcher(name).matches()) {
         return Long.parseLong(name);
      }
      Matcher matcher = NUMBER.matcher(name);
      Long found = null;
      while (matcher.find()) {
         if (found != null) {
            return null;
         }
         found = Long.parseLong(matcher.group());
      }
      return found;
   }

   static boolean isAnswerBook(ItemStack stack) {
      if (stack.isEmpty()) {
         return false;
      }
      for (Component line : lore(stack)) {
         if (letters(line.getString()).contains(ANSWER_HINT)) {
            return true;
         }
      }
      return false;
   }

   private static List<Component> lore(ItemStack stack) {
      return stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines();
   }

   /**
    * Lower case, without colour codes, spacing or invisible characters; any style of digit becomes
    * 0-9, and the usual look-alikes of the operators become + - * /.
    */
   static String clean(String raw) {
      String text = Normalizer.normalize(FORMATTING.matcher(raw).replaceAll(""), Normalizer.Form.NFKC);
      StringBuilder out = new StringBuilder(text.length());
      text.codePoints().forEach(cp -> {
         int type = Character.getType(cp);
         if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || type == Character.FORMAT || type == Character.CONTROL
            || type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK || type == Character.PRIVATE_USE
            || cp == 0xFFFD) {
            return;
         }
         int digit = Character.digit(cp, 10);
         if (digit >= 0) {
            out.append((char)('0' + digit));
            return;
         }
         switch (cp) {
            case '−', '–', '—', '‐', '‑', '‒', '﹣', '➖' -> out.append('-');
            case '×', '✕', '✖', '∗', '⋅', '·', '•', '⨯', '✗' -> out.append('*');
            case '÷', '∕', '⁄', '➗' -> out.append('/');
            case '➕' -> out.append('+');
            default -> out.appendCodePoint(Character.toLowerCase(cp));
         }
      });
      return TIMES_LETTER.matcher(out).replaceAll("*");
   }

   /** Only the letters of the text, lower case. */
   private static String letters(String raw) {
      String text = clean(raw);
      StringBuilder out = new StringBuilder(text.length());
      text.codePoints().filter(Character::isLetter).forEach(out::appendCodePoint);
      return out.toString();
   }

   static void playChime() {
      Thread.ofPlatform().daemon().name("World Autofish math game chime").start(() -> {
         try (SourceDataLine var0 = AudioSystem.getSourceDataLine(FORMAT)) {
            byte[] var1 = chime();
            var0.open(FORMAT);
            var0.start();
            var0.write(var1, 0, var1.length);
            var0.drain();
         } catch (IllegalArgumentException | SecurityException | LineUnavailableException var5) {
            if (!playMacChime()) {
               LOGGER.warn("Could not play the math game chime through desktop audio", var5);
            }
         }
      });
   }

   private static boolean playMacChime() {
      if (Files.isExecutable(MAC_AUDIO_PLAYER) && Files.isRegularFile(MAC_CHIME)) {
         try {
            Process var0 = new ProcessBuilder(MAC_AUDIO_PLAYER.toString(), MAC_CHIME.toString())
               .redirectOutput(Redirect.DISCARD)
               .redirectError(Redirect.DISCARD)
               .start();

            boolean var1;
            try {
               var1 = var0.waitFor(4L, TimeUnit.SECONDS) && var0.exitValue() == 0;
            } finally {
               if (var0.isAlive()) {
                  var0.destroy();
               }
            }

            return var1;
         } catch (SecurityException | IOException var7) {
            LOGGER.debug("Could not open the macOS sound fallback", var7);
            return false;
         } catch (InterruptedException var8) {
            Thread.currentThread().interrupt();
            return false;
         }
      } else {
         return false;
      }
   }

   static byte[] chime() {
      byte[] var0 = new byte[28224];
      tone(var0, 0, 115, 880);
      tone(var0, 155, 165, 1175);
      return var0;
   }

   private static void tone(byte[] var0, int var1, int var2, int var3) {
      int var4 = 44100 * var1 / 1000;
      int var5 = 44100 * var2 / 1000;
      short var6 = 441;

      for (int var7 = 0; var7 < var5; var7++) {
         double var8 = Math.min(1.0, (double)Math.min(var7, var5 - var7 - 1) / var6);
         int var10 = (int)(9000.0 * var8 * Math.sin((Math.PI * 2) * var3 * var7 / 44100.0));
         int var11 = 2 * (var4 + var7);
         var0[var11] = (byte)var10;
         var0[var11 + 1] = (byte)(var10 >> 8);
      }
   }
}
