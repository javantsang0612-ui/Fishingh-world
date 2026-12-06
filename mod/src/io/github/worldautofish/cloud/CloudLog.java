package io.github.worldautofish.cloud;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the cloud classes write their log lines. Every line is scrubbed first: a device token the
 * mod holds (or held a moment ago) is replaced by {@code ***}, so a token cannot reach a log even
 * if some library put it into an error text. Exceptions are logged as one short line, never with
 * a stack trace.
 *
 * <p>By default lines go to the JDK's {@link System.Logger} named {@code world_autofish}. The game
 * side may route them elsewhere with {@link #setSink}. All methods may be called from any thread.
 */
public final class CloudLog {
   /** How serious a line is. */
   public enum Level {
      INFO,
      WARN
   }

   /** Receives the scrubbed log lines. May be called from any thread. */
   public interface Sink {
      /** Takes one line. Must not throw and must not block for long. */
      void log(Level level, String message);
   }

   private static final Sink DEFAULT = (level, message) -> System.getLogger("world_autofish")
      .log(level == Level.WARN ? System.Logger.Level.WARNING : System.Logger.Level.INFO, "[World Autofish cloud] " + message);
   private static final int KEPT_SECRETS = 4;

   private static volatile Sink sink = DEFAULT;
   private static volatile List<String> secrets = List.of();

   private CloudLog() {
   }

   /** Sends the log lines to another place (null: back to the default). Any thread. */
   public static void setSink(Sink newSink) {
      sink = newSink == null ? DEFAULT : newSink;
   }

   /** Remembers a secret that must never be printed. The last few are kept. Any thread. */
   static synchronized void protect(String secret) {
      if (secret == null || secret.length() < 8 || secrets.contains(secret)) {
         return;
      }
      List<String> next = new ArrayList<>(secrets);
      next.add(secret);
      while (next.size() > KEPT_SECRETS) {
         next.remove(0);
      }
      secrets = List.copyOf(next);
   }

   /** The text with every protected secret replaced by {@code ***}. Any thread. */
   public static String scrub(String text) {
      if (text == null) {
         return "";
      }
      String out = text;
      for (String secret : secrets) {
         if (out.contains(secret)) {
            out = out.replace(secret, "***");
         }
      }
      return out;
   }

   /** One short line for an exception: its kind and its message, scrubbed. Any thread. */
   public static String describe(Throwable error) {
      if (error == null) {
         return "unknown error";
      }
      String message = error.getMessage();
      String name = error.getClass().getSimpleName();
      return scrub(message == null || message.isBlank() ? name : name + ": " + message);
   }

   static void info(String message) {
      emit(Level.INFO, message);
   }

   static void warn(String message) {
      emit(Level.WARN, message);
   }

   private static void emit(Level level, String message) {
      try {
         sink.log(level, scrub(message));
      } catch (Throwable ignored) {
         // A broken log sink must not break the mod.
      }
   }
}
