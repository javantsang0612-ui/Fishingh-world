package io.github.worldautofish.cloud;

import com.google.gson.JsonObject;
import java.util.Set;

/**
 * A command from the dashboard that passed the link's checks (PROTOCOL.md, section 4) and waits
 * for the game thread. Immutable; any thread. Do not change {@code args}.
 *
 * @param id the command's UUID; report progress under it
 * @param seq its number, higher than every command accepted before
 * @param type one of {@link #TYPES}
 * @param args the arguments, never null
 * @param issuedAt when the backend issued it (its clock, ms)
 * @param expiresAt when it stops being valid (the backend's clock, ms)
 */
public record RemoteCommand(String id, long seq, String type, JsonObject args, long issuedAt, long expiresAt) {
   public static final String START = "start";
   public static final String STOP = "stop";
   public static final String PAUSE = "pause";
   public static final String RESUME = "resume";
   public static final String RESTART = "restart";
   public static final String SELL = "sell";
   public static final String RETURN_TO_SPOT = "return_to_spot";
   public static final String SCREENSHOT = "screenshot";
   public static final String RESET_SESSION = "reset_session";
   public static final String SET_AUTO_SCREENSHOTS = "set_auto_screenshots";
   public static final String CHAT = "chat";
   public static final String COMMAND = "command";
   /** Every command this version of the mod knows. The link refuses any other. */
   public static final Set<String> TYPES = Set.of(
      START, STOP, PAUSE, RESUME, RESTART, SELL, RETURN_TO_SPOT, SCREENSHOT, RESET_SESSION, SET_AUTO_SCREENSHOTS, CHAT, COMMAND);
   public static final int MAX_TEXT = 256;

   /** The "text" argument of a chat or command; null when there is none. */
   public String text() {
      return Json.string(this.args, "text");
   }

   /**
    * What is wrong with the text of a "chat" or "command", in words a person can read; null when
    * it is fine. The rules: 1 to 256 characters, no line breaks, control characters or formatting codes (§), a chat
    * text does not start with a slash, a command text is written without its leading slash.
    */
   public static String textProblem(String type, String text) {
      if (text == null || text.isBlank()) {
         return "The text is empty.";
      }
      if (text.length() > MAX_TEXT) {
         return "The text is longer than " + MAX_TEXT + " characters.";
      }
      for (int i = 0; i < text.length(); i++) {
         char c = text.charAt(i);
         if (Character.isISOControl(c) || c == ' ' || c == ' ') {
            return "The text contains a line break or a control character.";
         }
         if (c == '§') {
            return "Formatting codes (§) cannot be sent.";
         }
      }
      if (text.startsWith("/")) {
         return CHAT.equals(type) ? "A chat message must not start with a slash." : "Write the command without the leading slash.";
      }
      return null;
   }
}
