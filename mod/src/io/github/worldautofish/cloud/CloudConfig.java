package io.github.worldautofish.cloud;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The online integration's own config file, {@code config/world-autofish-cloud.json}: switched on
 * or off, the backend's address, the device token from pairing, and what the backend last told
 * the mod.
 *
 * <p>Thread-safe. The getters and setters only touch memory and may be called from any thread.
 * {@link #load} and {@link #save} touch the disk: load once while the mod starts, and leave saving
 * to {@link CloudLink}, which does it on its own thread after every change it makes.
 *
 * <p>The token is a secret. It is in the file (readable by the owner alone where the file system
 * can say so) and nowhere else: not in {@link #toString}, not in a log line, not in an exception.
 */
public final class CloudConfig {
   /** The file's name inside the game's config folder. */
   public static final String FILE_NAME = "world-autofish-cloud.json";
   private static final int MAX_NAME = 64;
   private static final long MAX_FILE_BYTES = 1L << 20;

   private final Path file;
   private final Object writeLock = new Object();
   private boolean enabled;
   private String backendUrl = "";
   private String token;
   private String deviceId;
   private String deviceName;
   private String installId = UUID.randomUUID().toString();
   private long commandSeq;
   private boolean revoked;
   private JsonObject settingsJson = new JsonObject();
   private CloudSettings settings = CloudSettings.DEFAULTS;
   private boolean dirty;

   private CloudConfig(Path file) {
      this.file = file;
   }

   /**
    * Reads the config file, or starts with a fresh one (switched off, not paired) when there is
    * none. A file that cannot be read is moved aside as {@code <name>.damaged-<time>} and a fresh
    * config is used; this never throws. Touches the disk: call it once at startup.
    */
   public static CloudConfig load(Path file) {
      CloudConfig config = new CloudConfig(file);
      try {
         if (!Files.exists(file)) {
            config.dirty = true;
            return config;
         }
         if (Files.size(file) > MAX_FILE_BYTES) {
            throw new IOException("the file is too large");
         }
         JsonObject json = Json.object(Files.readString(file, StandardCharsets.UTF_8));
         if (json == null) {
            throw new IOException("the file is not a JSON object");
         }
         config.enabled = Json.bool(json, "enabled", false);
         String url = Json.string(json, "backendUrl");
         config.backendUrl = url == null ? "" : url.trim();
         String token = blankToNull(Json.string(json, "token"));
         CloudLog.protect(token);
         if (token != null && !usableToken(token)) {
            CloudLog.warn("The device token in the cloud config file is not usable. Pair the device again.");
            token = null;
            config.dirty = true;
         }
         config.token = token;
         config.deviceId = blankToNull(Json.string(json, "deviceId"));
         config.deviceName = blankToNull(Json.string(json, "deviceName"));
         String install = Json.string(json, "installId");
         if (isUuid(install)) {
            config.installId = install;
         } else {
            config.dirty = true;
         }
         config.commandSeq = Math.max(0L, Json.number(json, "commandSeq", 0L));
         config.revoked = Json.bool(json, "revoked", false);
         JsonObject settings = Json.child(json, "settings");
         if (settings != null) {
            config.settingsJson = settings.deepCopy();
            config.settings = CloudSettings.from(config.settingsJson);
         }
      } catch (Exception e) {
         Path aside = AtomicFiles.setAside(file, System.currentTimeMillis());
         CloudLog.warn("The cloud config file could not be read (" + CloudLog.describe(e) + "). Starting with a fresh one"
            + (aside == null ? "." : "; the old file is kept as " + aside.getFileName() + "."));
         CloudConfig fresh = new CloudConfig(file);
         fresh.dirty = true;
         return fresh;
      }
      return config;
   }

   /** Writes the file if something changed since the last save. Touches the disk; never throws. Returns false when the write failed. */
   public boolean saveIfChanged() {
      synchronized (this) {
         if (!this.dirty) {
            return true;
         }
      }
      return this.save();
   }

   /**
    * Writes the file now: to a temporary file first, which then replaces the real one. Touches the
    * disk; never throws. Returns false when the write failed (it is tried again at the next save).
    */
   public boolean save() {
      synchronized (this.writeLock) {
         String text;
         synchronized (this) {
            JsonObject json = new JsonObject();
            json.addProperty("enabled", this.enabled);
            json.addProperty("backendUrl", this.backendUrl);
            json.addProperty("token", this.token);
            json.addProperty("deviceId", this.deviceId);
            json.addProperty("deviceName", this.deviceName);
            json.addProperty("installId", this.installId);
            json.addProperty("commandSeq", this.commandSeq);
            json.addProperty("revoked", this.revoked);
            json.add("settings", this.settingsJson.deepCopy());
            text = Json.text(json);
            this.dirty = false;
         }
         try {
            AtomicFiles.write(this.file, text.getBytes(StandardCharsets.UTF_8), true);
            return true;
         } catch (Exception e) {
            synchronized (this) {
               this.dirty = true;
            }
            CloudLog.warn("The cloud config file could not be written: " + CloudLog.describe(e));
            return false;
         }
      }
   }

   /** The file this config lives in. */
   public Path file() {
      return this.file;
   }

   /** Whether the online integration is switched on. */
   public synchronized boolean enabled() {
      return this.enabled;
   }

   /** The backend's address in its normal form ("https://example.org"), or "" when none is set. */
   public synchronized String backendUrl() {
      return this.backendUrl;
   }

   /** Whether the mod holds a device token. */
   public synchronized boolean paired() {
      return this.token != null;
   }

   /** Whether the backend took this device's access away (until it is paired again). */
   public synchronized boolean revoked() {
      return this.revoked;
   }

   /** The device's id at the backend; null before pairing. */
   public synchronized String deviceId() {
      return this.deviceId;
   }

   /** The device's name as the dashboard shows it; null before pairing. */
   public synchronized String deviceName() {
      return this.deviceName;
   }

   /** The id of this installation's event stream. It follows the event buffer file (see {@link EventBuffer#installId}). */
   public synchronized String installId() {
      return this.installId;
   }

   /** The highest command number accepted so far (replay protection). */
   public synchronized long commandSeq() {
      return this.commandSeq;
   }

   /** The settings the backend sent last; the defaults before it sent any. */
   public synchronized CloudSettings settings() {
      return this.settings;
   }

   /** The device token, for the link alone. Never pass it to anything that prints, logs or draws. */
   synchronized String token() {
      return this.token;
   }

   synchronized void setEnabled(boolean enabled) {
      if (this.enabled != enabled) {
         this.enabled = enabled;
         this.dirty = true;
      }
   }

   /** Stores an address that {@link #normalizeUrl} produced (or ""). */
   synchronized void setBackendUrl(String normalized) {
      String url = normalized == null ? "" : normalized;
      if (!url.equals(this.backendUrl)) {
         this.backendUrl = url;
         this.dirty = true;
      }
   }

   /** Stores what a successful pairing returned. The command counter starts again, as the device is new to the backend. */
   synchronized void setPairing(String deviceId, String token, String deviceName) {
      CloudLog.protect(token);
      this.deviceId = deviceId;
      this.token = token;
      this.deviceName = cleanName(deviceName);
      this.commandSeq = 0L;
      this.revoked = false;
      this.dirty = true;
   }

   /** Forgets the token. {@code revoked} says whether the backend took the access away (true) or the owner unpaired (false). */
   synchronized void forgetToken(boolean revoked) {
      this.token = null;
      this.commandSeq = 0L;
      this.revoked = revoked;
      this.dirty = true;
   }

   synchronized void setDevice(String deviceId, String deviceName) {
      String name = cleanName(deviceName);
      if (deviceId != null && !deviceId.equals(this.deviceId)) {
         this.deviceId = deviceId;
         this.dirty = true;
      }
      if (name != null && !name.equals(this.deviceName)) {
         this.deviceName = name;
         this.dirty = true;
      }
   }

   synchronized void setInstallId(String installId) {
      if (installId != null && !installId.equals(this.installId)) {
         this.installId = installId;
         this.dirty = true;
      }
   }

   synchronized void setCommandSeq(long seq) {
      if (seq != this.commandSeq) {
         this.commandSeq = seq;
         this.dirty = true;
      }
   }

   /**
    * Takes over the fields of a settings object from the backend; fields it does not carry keep
    * their last value. Returns true when a setting changed.
    */
   synchronized boolean mergeSettings(JsonObject incoming) {
      if (incoming == null) {
         return false;
      }
      JsonObject merged = this.settingsJson.deepCopy();
      for (Map.Entry<String, JsonElement> entry : incoming.entrySet()) {
         merged.add(entry.getKey(), entry.getValue().deepCopy());
      }
      if (merged.equals(this.settingsJson)) {
         return false;
      }
      this.settingsJson = merged;
      CloudSettings before = this.settings;
      this.settings = CloudSettings.from(merged);
      this.dirty = true;
      return !this.settings.equals(before);
   }

   /** A device name fit to send: one line, at most 64 characters; null when nothing is left. */
   static String cleanName(String raw) {
      String name = Amounts.clean(raw);
      if (name.length() > MAX_NAME) {
         name = name.substring(0, MAX_NAME).trim();
      }
      return name.isEmpty() ? null : name;
   }

   private static String blankToNull(String text) {
      return text == null || text.isBlank() ? null : text.trim();
   }

   /** Whether a text can be a device token: 20 to 512 visible ASCII characters, so it is safe in an HTTP header. */
   static boolean usableToken(String token) {
      if (token == null || token.length() < 20 || token.length() > 512) {
         return false;
      }
      for (int i = 0; i < token.length(); i++) {
         char c = token.charAt(i);
         if (c <= ' ' || c > '~') {
            return false;
         }
      }
      return true;
   }

   static boolean isUuid(String text) {
      if (text == null || text.length() != 36) {
         return false;
      }
      try {
         UUID.fromString(text);
         return true;
      } catch (IllegalArgumentException e) {
         return false;
      }
   }

   // ---------------------------------------------------------------- Addresses

   /**
    * What is wrong with a backend address a person typed, in plain words; null when it is fine.
    * The rules: https only, except that http is allowed for localhost, 127.0.0.1 and ::1
    * (development); no user name, query or fragment. Any thread.
    */
   public static String urlProblem(String raw) {
      try {
         normalizeUrl(raw);
         return null;
      } catch (IllegalArgumentException e) {
         return e.getMessage();
      }
   }

   /**
    * The normal form of a backend address: scheme, host, port if given, and path without a
    * trailing slash. An address typed without a scheme gets https. Any thread.
    *
    * @throws IllegalArgumentException with a message a person can read when the address is not allowed
    */
   public static String normalizeUrl(String raw) {
      String text = raw == null ? "" : raw.trim();
      if (text.isEmpty()) {
         throw new IllegalArgumentException("Enter the backend's address.");
      }
      if (!text.contains("://")) {
         text = "https://" + text;
      }
      URI uri;
      try {
         uri = new URI(text);
      } catch (Exception e) {
         throw new IllegalArgumentException("That is not a valid address.");
      }
      String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
      if (host.isEmpty() || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
         throw new IllegalArgumentException("That is not a valid address.");
      }
      if (scheme.equals("http")) {
         if (!host.equals("localhost") && !host.equals("127.0.0.1") && !host.equals("[::1]")) {
            throw new IllegalArgumentException("Plain http is only allowed for localhost. Use https.");
         }
      } else if (!scheme.equals("https")) {
         throw new IllegalArgumentException("The address must start with https://.");
      }
      String path = uri.getRawPath() == null ? "" : uri.getRawPath();
      while (path.endsWith("/")) {
         path = path.substring(0, path.length() - 1);
      }
      return scheme + "://" + host + (uri.getPort() >= 0 ? ":" + uri.getPort() : "") + path;
   }

   /** The address of an API path ("/api/health") at a normalized backend address. */
   public static URI httpUri(String normalizedUrl, String path) {
      return URI.create(normalizedUrl + path);
   }

   /** The device WebSocket's address for a normalized backend address: https becomes wss, http becomes ws. */
   public static URI webSocketUri(String normalizedUrl) {
      String ws = normalizedUrl.startsWith("https://") ? "wss://" + normalizedUrl.substring("https://".length()) : "ws://" + normalizedUrl.substring("http://".length());
      return URI.create(ws + "/ws/device");
   }

   /** The config without its secret: the token shows only as "set" or "none". */
   @Override
   public synchronized String toString() {
      return "CloudConfig[enabled=" + this.enabled + ", backendUrl=" + this.backendUrl + ", token=" + (this.token == null ? "none" : "set")
         + ", deviceId=" + this.deviceId + ", deviceName=" + this.deviceName + ", installId=" + this.installId + ", commandSeq=" + this.commandSeq
         + ", revoked=" + this.revoked + ", settings=" + this.settings + "]";
   }
}
