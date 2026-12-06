package io.github.worldautofish.cloud;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.StringReader;

/**
 * Small JSON helpers shared by the cloud classes. Nothing here throws on bad input: a value that
 * is missing or of the wrong kind comes back as the fallback. Any thread.
 */
final class Json {
   private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().setStrictness(Strictness.STRICT).create();

   private Json() {
   }

   /** The JSON text of an element, nulls included. Throws IllegalArgumentException for NaN or infinite numbers. */
   static String text(JsonElement element) {
      return GSON.toJson(element);
   }

   /** Parses one strict JSON object that fills the whole text; null when it is anything else. */
   static JsonObject object(String text) {
      if (text == null || text.isEmpty()) {
         return null;
      }
      try {
         JsonReader reader = new JsonReader(new StringReader(text));
         reader.setStrictness(Strictness.STRICT);
         JsonElement element = JsonParser.parseReader(reader);
         if (reader.peek() != JsonToken.END_DOCUMENT || element == null || !element.isJsonObject()) {
            return null;
         }
         return element.getAsJsonObject();
      } catch (Exception | StackOverflowError e) {
         return null;
      }
   }

   /** The string under a key; null unless it is a JSON string. */
   static String string(JsonObject object, String key) {
      JsonElement element = object == null ? null : object.get(key);
      if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
         return null;
      }
      return element.getAsString();
   }

   /** The whole number under a key; the fallback unless it is a JSON number. */
   static long number(JsonObject object, String key, long fallback) {
      JsonElement element = object == null ? null : object.get(key);
      if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
         return fallback;
      }
      try {
         double value = element.getAsDouble();
         if (Double.isNaN(value) || Double.isInfinite(value)) {
            return fallback;
         }
         return (long)value;
      } catch (RuntimeException e) {
         return fallback;
      }
   }

   /** The boolean under a key; the fallback unless it is a JSON boolean. */
   static boolean bool(JsonObject object, String key, boolean fallback) {
      JsonElement element = object == null ? null : object.get(key);
      if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
         return fallback;
      }
      return element.getAsBoolean();
   }

   /** The object under a key; null unless it is a JSON object. */
   static JsonObject child(JsonObject object, String key) {
      JsonElement element = object == null ? null : object.get(key);
      return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
   }
}
