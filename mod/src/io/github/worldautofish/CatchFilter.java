package io.github.worldautofish;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.equipment.Equippable;

final class CatchFilter {
   private static final Pattern FORMATTING = Pattern.compile("(?i)§[0-9a-fk-orx]");
   private static final Pattern RARITY = Pattern.compile("rarity\\s*:\\s*(.+)");
   private static final Pattern WEIGHT = Pattern.compile("weight\\s*:\\s*[0-9][0-9,.]*\\s*kg");
   private static final Pattern FISH_PRICE = Pattern.compile("sell to .+ for \\$[0-9][0-9,.]*");
   private static final Pattern MULTIPLIER = Pattern.compile("temporary multiplier\\s*\\([x×]\\s*[0-9]+\\)");

   private CatchFilter() {
   }

   static CatchFilter.Decision classify(ItemStack var0) {
      if (!var0.isEmpty() && !(var0.getItem() instanceof FishingRodItem)) {
         List<Component> var1 = ((ItemLore)var0.getOrDefault(DataComponents.LORE, ItemLore.EMPTY)).lines();
         boolean var2 = false;
         boolean var3 = false;
         boolean var4 = false;
         boolean var5 = false;
         boolean var6 = false;
         int var7 = 0;

         for (Component var9 : var1) {
            String var10 = normalize(var9.getString());
            Matcher var11 = RARITY.matcher(var10);
            if (var11.matches()) {
               var7++;
               String var12 = var11.group(1);
               switch (var12) {
                  case "exotic":
                  case "legendary":
                  case "mythic":
                     var6 = true;
                     break;
                  case "common":
                  case "uncommon":
                  case "rare":
                  case "epic":
                     var5 = true;
               }
            }

            String var13 = rarityOf(clean(var9.getString()));
            if ("exotic".equals(var13) || "legendary".equals(var13) || "mythic".equals(var13) || "mythical".equals(var13)) {
               var6 = true;
            }
            var2 |= WEIGHT.matcher(var10).matches();
            var3 |= FISH_PRICE.matcher(var10).matches();
            var4 |= var10.equals("right-click to redeem");
         }

         boolean var14 = isArmor(var0);
         if (!var6 || var14 && (!var2 || !var3)) {
            if (!var14 && (!var1.isEmpty() || !isOrdinaryFish(var0))) {
               if (var7 == 1 && var5 && var2 && var3) {
                  return CatchFilter.Decision.DROP;
               } else {
                  return var7 == 0 && var4 && MULTIPLIER.matcher(normalize(var0.getHoverName().getString())).matches()
                     ? CatchFilter.Decision.DROP
                     : CatchFilter.Decision.KEEP;
               }
            } else {
               return CatchFilter.Decision.DROP;
            }
         } else {
            return CatchFilter.Decision.PROTECTED;
         }
      } else {
         return CatchFilter.Decision.KEEP;
      }
   }

   private static boolean isArmor(ItemStack var0) {
      if (var0.is(var0x -> var0x.is(ItemTags.HEAD_ARMOR) || var0x.is(ItemTags.CHEST_ARMOR) || var0x.is(ItemTags.LEG_ARMOR) || var0x.is(ItemTags.FOOT_ARMOR))) {
         return true;
      } else {
         Equippable var1 = (Equippable)var0.get(DataComponents.EQUIPPABLE);
         return var1 != null
            && var1.slot().isArmor()
            && ((ItemAttributeModifiers)var0.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY))
               .modifiers()
               .stream()
               .anyMatch(var0x -> Attributes.ARMOR.equals(var0x.attribute()));
      }
   }

   private static boolean isOrdinaryFish(ItemStack var0) {
      Item var1 = var0.getItem();
      if (var1 != Items.COD && var1 != Items.SALMON && var1 != Items.TROPICAL_FISH && var1 != Items.PUFFERFISH) {
         return false;
      } else {
         if (var0.has(DataComponents.CUSTOM_NAME)) {
            String var2 = normalize(var0.getHoverName().getString());
            switch (var2) {
               case "cod":
               case "raw cod":
               case "salmon":
               case "raw salmon":
               case "tropical fish":
               case "pufferfish":
                  break;
               default:
                  return false;
            }
         }

         return true;
      }
   }

   private static final Pattern ANY_WEIGHT = Pattern.compile("weight[^0-9]{0,6}[0-9][0-9,.]*\\s*(kg|g|lbs?|pounds?|kilograms?|grams?|oz)?");
   private static final Pattern ANY_PRICE = Pattern.compile("(sell|worth|value|price).*\\$\\s*[0-9]|\\$\\s*[0-9].*(sell|worth|value)");
   private static final List<String> RARITIES = List.of("common", "uncommon", "rare", "epic", "exotic", "legendary", "mythic", "mythical");

   /**
    * Whether an item is a fish the vendor buys. Fish carry a weight line and a price line
    * ("Sell to ... for $..."); the wording of either may differ for rarer fish, so either one
    * together with a rarity line also counts. Rods, armour and redeemable items never count.
    */
   static boolean isFish(ItemStack stack) {
      if (stack.isEmpty() || stack.getItem() instanceof FishingRodItem || isArmor(stack)) {
         return false;
      }
      List<String> lines = new java.util.ArrayList<>();
      for (Component line : stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines()) {
         lines.add(line.getString());
      }
      return fishLore(lines);
   }

   /** Whether these lore lines (as shown) are a fish's: see {@link #isFish(ItemStack)}. */
   static boolean fishLore(List<String> lines) {
      boolean weight = false;
      boolean price = false;
      boolean rarity = false;
      boolean redeem = false;
      for (String line : lines) {
         String text = clean(line);
         // A total (on a sell button or an info item) is not one fish's weight or price.
         boolean total = text.contains("total");
         weight |= WEIGHT.matcher(text).matches() || !total && ANY_WEIGHT.matcher(text).find();
         price |= FISH_PRICE.matcher(text).matches() || !total && ANY_PRICE.matcher(text).find();
         rarity |= rarityOf(text) != null;
         redeem |= text.contains("right-click to redeem") || text.contains("right click to redeem");
      }
      if (redeem) {
         return false;
      }
      return weight && price || rarity && (weight || price);
   }

   /** The rarity a lore line states ("Rarity: Exotic", "✦ EXOTIC ✦", "Legendary Fish"), or null. */
   static String rarityOf(String text) {
      String letters = text.replaceAll("[^a-z ]", " ").trim().replaceAll("\\s+", " ");
      if (letters.startsWith("rarity ")) {
         letters = letters.substring(7);
      }
      for (String rarity : RARITIES) {
         if (letters.equals(rarity) || letters.startsWith(rarity + " ")) {
            return rarity;
         }
      }
      return null;
   }

   /** Lower case without colour codes, invisible characters or odd spaces. */
   static String clean(String raw) {
      String text = java.text.Normalizer.normalize(FORMATTING.matcher(raw).replaceAll(""), java.text.Normalizer.Form.NFKC);
      StringBuilder out = new StringBuilder(text.length());
      text.codePoints().forEach(cp -> {
         int type = Character.getType(cp);
         if (Character.isSpaceChar(cp) || Character.isWhitespace(cp)) {
            out.append(' ');
         } else if (type != Character.FORMAT && type != Character.CONTROL && type != Character.PRIVATE_USE && type != Character.NON_SPACING_MARK) {
            out.appendCodePoint(cp);
         }
      });
      return out.toString().replaceAll(" +", " ").strip().toLowerCase(Locale.ROOT);
   }

   static String normalize(String var0) {
      return FORMATTING.matcher(var0).replaceAll("").replace(' ', ' ').strip().toLowerCase(Locale.ROOT);
   }

   static enum Decision {
      KEEP,
      DROP,
      PROTECTED;
   }
}
