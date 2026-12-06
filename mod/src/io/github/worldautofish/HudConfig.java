package io.github.worldautofish;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * How the in-game statistics panel looks and where it sits: shown or not, compact or expanded,
 * which lines, the corner it is anchored to and its distance from it, scale and background
 * opacity. Saved as {@code config/world_autofish/hud.json}. No game classes; client thread (the
 * file is read once at startup and written on a worker thread from a {@link #toJson} copy).
 */
final class HudConfig {
   static final String FILE_NAME = "hud.json";
   static final float MIN_SCALE = 0.5F;
   static final float MAX_SCALE = 2.0F;
   /** Every line the panel can show, top to bottom. */
   static final List<String> LINES = List.of(
      "status", "session", "money", "tokens", "combined", "moneyRate", "tokenRate", "fish", "sold", "inventory", "connection");

   /** The corner of the screen the panel keeps its distance to. */
   enum Anchor {
      TOP_LEFT,
      TOP_RIGHT,
      BOTTOM_LEFT,
      BOTTOM_RIGHT;

      boolean right() {
         return this == TOP_RIGHT || this == BOTTOM_RIGHT;
      }

      boolean bottom() {
         return this == BOTTOM_LEFT || this == BOTTOM_RIGHT;
      }
   }

   boolean visible = true;
   boolean compact;
   Anchor anchor = Anchor.TOP_LEFT;
   /** Distance from the anchored corner, in GUI pixels. */
   int x = 4;
   int y = 4;
   float scale = 1.0F;
   /** The background's opacity, 0 (none) to 1. */
   float opacity = 0.65F;
   private final Map<String, Boolean> lines = new LinkedHashMap<>();

   HudConfig() {
      for (String line : LINES) {
         this.lines.put(line, true);
      }
   }

   boolean shows(String line) {
      return Boolean.TRUE.equals(this.lines.get(line));
   }

   void show(String line, boolean shown) {
      if (this.lines.containsKey(line)) {
         this.lines.put(line, shown);
      }
   }

   void setScale(double value) {
      this.scale = (float)Math.max(MIN_SCALE, Math.min(MAX_SCALE, Double.isFinite(value) ? value : 1.0));
   }

   void setOpacity(double value) {
      this.opacity = (float)Math.max(0.0, Math.min(1.0, Double.isFinite(value) ? value : 0.65));
   }

   /** Back to the defaults (keeps whether the panel is shown). */
   void reset() {
      HudConfig fresh = new HudConfig();
      this.compact = fresh.compact;
      this.anchor = fresh.anchor;
      this.x = fresh.x;
      this.y = fresh.y;
      this.scale = fresh.scale;
      this.opacity = fresh.opacity;
      this.lines.putAll(fresh.lines);
   }

   HudConfig copy() {
      return fromJson(this.toJson());
   }

   /**
    * Where the panel's top left corner goes on a screen of {@code guiWidth} x {@code guiHeight},
    * for a panel of {@code width} x {@code height} (already scaled). Always on the screen.
    */
   int[] position(int guiWidth, int guiHeight, int width, int height) {
      int left = this.anchor.right() ? guiWidth - width - this.x : this.x;
      int top = this.anchor.bottom() ? guiHeight - height - this.y : this.y;
      left = Math.max(0, Math.min(left, guiWidth - width));
      top = Math.max(0, Math.min(top, guiHeight - height));
      return new int[] {left, top};
   }

   /** The panel was dragged so its top left corner is at (left, top): anchored to the nearest corner from now on. */
   void moveTo(int left, int top, int guiWidth, int guiHeight, int width, int height) {
      int l = Math.max(0, Math.min(left, guiWidth - width));
      int t = Math.max(0, Math.min(top, guiHeight - height));
      boolean right = l + width / 2 > guiWidth / 2;
      boolean bottom = t + height / 2 > guiHeight / 2;
      this.anchor = bottom ? (right ? Anchor.BOTTOM_RIGHT : Anchor.BOTTOM_LEFT) : (right ? Anchor.TOP_RIGHT : Anchor.TOP_LEFT);
      this.x = Math.max(0, right ? guiWidth - width - l : l);
      this.y = Math.max(0, bottom ? guiHeight - height - t : t);
   }

   JsonObject toJson() {
      JsonObject json = new JsonObject();
      json.addProperty("visible", this.visible);
      json.addProperty("layout", this.compact ? "compact" : "expanded");
      json.addProperty("anchor", this.anchor.name().toLowerCase(Locale.ROOT));
      json.addProperty("x", this.x);
      json.addProperty("y", this.y);
      json.addProperty("scale", this.scale);
      json.addProperty("opacity", this.opacity);
      JsonObject shown = new JsonObject();
      this.lines.forEach(shown::addProperty);
      json.add("lines", shown);
      return json;
   }

   /** Reads a saved config leniently: what is missing or wrong keeps its default. */
   static HudConfig fromJson(JsonObject json) {
      HudConfig config = new HudConfig();
      if (json == null) {
         return config;
      }
      config.visible = bool(json, "visible", config.visible);
      config.compact = "compact".equals(string(json, "layout"));
      String anchor = string(json, "anchor");
      for (Anchor a : Anchor.values()) {
         if (a.name().equalsIgnoreCase(anchor == null ? "" : anchor)) {
            config.anchor = a;
         }
      }
      config.x = (int)Math.max(0, Math.min(10_000, number(json, "x", config.x)));
      config.y = (int)Math.max(0, Math.min(10_000, number(json, "y", config.y)));
      config.setScale(number(json, "scale", config.scale));
      config.setOpacity(number(json, "opacity", config.opacity));
      JsonElement shown = json.get("lines");
      if (shown != null && shown.isJsonObject()) {
         for (String line : LINES) {
            config.show(line, bool(shown.getAsJsonObject(), line, true));
         }
      }
      return config;
   }

   /** Reads the file; a missing or damaged file gives the defaults. Never throws. */
   static HudConfig load(Path file) {
      try {
         if (file != null && Files.isRegularFile(file) && Files.size(file) < 64 * 1024) {
            return fromJson(JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject());
         }
      } catch (Exception e) {
         // A damaged file: the defaults.
      }
      return new HudConfig();
   }

   /** Writes a {@link #toJson} copy to the file, through a temporary file. Touches the disk: not on the client thread. */
   static void save(Path file, JsonObject json) throws IOException {
      Files.createDirectories(file.getParent());
      Path temp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(temp, json.toString(), StandardCharsets.UTF_8);
      try {
         Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException e) {
         Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
      }
   }

   private static boolean bool(JsonObject json, String key, boolean fallback) {
      JsonElement e = json.get(key);
      return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : fallback;
   }

   private static double number(JsonObject json, String key, double fallback) {
      JsonElement e = json.get(key);
      return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsDouble() : fallback;
   }

   private static String string(JsonObject json, String key) {
      JsonElement e = json.get(key);
      return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
   }
}
