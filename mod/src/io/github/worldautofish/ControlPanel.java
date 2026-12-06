package io.github.worldautofish;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The control page: a small web server inside the game that shows what the mod is doing and
 * takes commands (start, stop, sell, disconnect, reconnect, chat).
 *
 * <p>Nothing here touches the game. The game thread hands over a status text and pictures of the
 * screen, and picks up the commands from a queue on its own tick.
 *
 * <p>Who may use it: a browser on the same computer, at {@code localhost}, needs no key. Anyone
 * else (a phone on the same network) needs the key from the config file, which the page on the
 * computer shows as a ready-made link.
 */
final class ControlPanel {
   static final int DEFAULT_PORT = 8765;
   /** The commands the page may send. */
   private static final Set<String> COMMANDS = Set.of("start", "stop", "sell", "mine", "disconnect", "reconnect", "close", "chat");
   private static final Logger LOGGER = LoggerFactory.getLogger("world_autofish");
   private static final int MAX_HEADER_BYTES = 8192;
   private static final int MAX_BODY_BYTES = 4096;
   private static final int MAX_LOG = 300;
   /** A picture of the screen is taken only while a page asked for one in the last few seconds. */
   private static final long SCREEN_WANTED_NANOS = TimeUnit.SECONDS.toNanos(4L);

   /** One command from the page. */
   record Command(String name, String text) {
   }

   private record LogEntry(long id, long time, String kind, String text) {
   }

   private static final ConcurrentLinkedQueue<Command> QUEUE = new ConcurrentLinkedQueue<>();
   private static final ArrayDeque<LogEntry> LOG = new ArrayDeque<>();
   private static long logId;

   private static volatile String status = "null";
   private static volatile long statusAt;
   private static volatile byte[] screen;
   private static volatile int screenFrame;
   private static volatile String screenError;
   private static volatile long screenWantedAt = System.nanoTime() - SCREEN_WANTED_NANOS;
   private static final AtomicBoolean ENCODING = new AtomicBoolean();

   private static volatile int port;
   private static volatile boolean lan;
   private static volatile String key = "";
   private static volatile String problem;
   private static volatile String lanAddress;
   private static volatile long lanAddressAt;
   private static byte[] page;
   private static boolean started;

   private static final ExecutorService WORKERS = new ThreadPoolExecutor(0, 8, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
      Thread thread = new Thread(runnable, "World Autofish control page");
      thread.setDaemon(true);
      return thread;
   });

   /** Packs the pictures, apart from the request workers so a busy page cannot hold the live view up (or the other way round). */
   private static final ExecutorService ENCODER = new ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
      Thread thread = new Thread(runnable, "World Autofish live view");
      thread.setDaemon(true);
      return thread;
   });

   private ControlPanel() {
   }

   // ---------------------------------------------------------------- Called by the game

   /** Starts the server, once. Problems are logged and shown by {@link #problem()}; they never stop the game. */
   static synchronized void start(Path configDir) {
      if (started) {
         return;
      }
      started = true;
      try {
         Properties config = loadConfig(configDir.resolve("world_autofish_panel.properties"));
         if (!Boolean.parseBoolean(config.getProperty("enabled"))) {
            problem = "The control page is turned off in config/world_autofish_panel.properties.";
            return;
         }
         lan = Boolean.parseBoolean(config.getProperty("lan"));
         key = config.getProperty("key");
         int wanted = Integer.parseInt(config.getProperty("port"));
         try (InputStream in = ControlPanel.class.getResourceAsStream("/assets/world_autofish/panel.html")) {
            if (in == null) {
               throw new IOException("panel.html is missing from the mod");
            }
            page = in.readAllBytes();
         }
         ServerSocket server = bind(wanted);
         port = server.getLocalPort();
         Thread thread = new Thread(() -> accept(server), "World Autofish control page (listening)");
         thread.setDaemon(true);
         thread.start();
         LOGGER.info("World Autofish control page: {}", localUrl());
      } catch (Exception e) {
         problem = "The control page could not start: " + e.getMessage();
         LOGGER.warn("World Autofish control page could not start", e);
      }
   }

   /** The address of the page on this computer, or null when it is not running. */
   static String localUrl() {
      return port == 0 ? null : "http://localhost:" + port + "/";
   }

   /** Why the page is not running, or null. */
   static String problem() {
      return problem;
   }

   /** The next command from the page, or null. */
   static Command poll() {
      return QUEUE.poll();
   }

   /** What the game is doing right now, as a JSON object. */
   static void status(String json) {
      status = json;
      statusAt = System.nanoTime();
   }

   /** Adds a line to the page's log. Kinds: "mod", "chat", "panel". */
   static void log(String kind, String text) {
      if (text == null || text.isBlank()) {
         return;
      }
      String shown = text.length() > 500 ? text.substring(0, 500) + "…" : text;
      synchronized (LOG) {
         LOG.addLast(new LogEntry(++logId, System.currentTimeMillis(), kind, shown));
         while (LOG.size() > MAX_LOG) {
            LOG.removeFirst();
         }
      }
   }

   /** Whether a page is showing the live view, so a picture of the screen is worth taking. */
   static boolean screenWanted() {
      return port != 0 && System.nanoTime() - screenWantedAt < SCREEN_WANTED_NANOS && !ENCODING.get();
   }

   /** A picture of the screen, as 0xRRGGBB pixels row by row. Packed into a PNG off the game thread. */
   static void offerScreen(int width, int height, int[] rgb) {
      if (!ENCODING.compareAndSet(false, true)) {
         return;
      }
      try {
         ENCODER.execute(() -> {
            try {
               screen = png(width, height, rgb);
               screenFrame++;
               screenError = null;
            } catch (Throwable t) {
               screenError = "The picture could not be packed: " + t;
            } finally {
               ENCODING.set(false);
            }
         });
      } catch (RejectedExecutionException e) {
         ENCODING.set(false);
      }
   }

   static void screenFailed(String why) {
      screenError = why;
   }

   // ---------------------------------------------------------------- Config

   private static Properties loadConfig(Path file) throws IOException {
      Properties config = new Properties();
      if (Files.isRegularFile(file)) {
         try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            config.load(reader);
         }
      }
      boolean changed = false;
      changed |= config.putIfAbsent("enabled", "true") == null;
      changed |= config.putIfAbsent("lan", "true") == null;
      changed |= config.putIfAbsent("port", Integer.toString(DEFAULT_PORT)) == null;
      String savedKey = config.getProperty("key", "");
      if (!savedKey.matches("[A-Za-z0-9]{8,64}")) {
         config.setProperty("key", newKey());
         changed = true;
      }
      try {
         int number = Integer.parseInt(config.getProperty("port").trim());
         if (number < 1024 || number > 65535) {
            throw new NumberFormatException();
         }
         config.setProperty("port", Integer.toString(number));
      } catch (NumberFormatException e) {
         config.setProperty("port", Integer.toString(DEFAULT_PORT));
         changed = true;
      }
      if (changed) {
         try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
               config.store(writer, "World Autofish control page. enabled: turn the page on or off. lan: let other devices on your"
                  + " network open it with the key. key: the password for those devices (never share it). port: where the page is served.");
            }
         } catch (IOException e) {
            LOGGER.warn("Could not save the control page config", e);
         }
      }
      return config;
   }

   private static String newKey() {
      String letters = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
      SecureRandom random = new SecureRandom();
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < 16; i++) {
         out.append(letters.charAt(random.nextInt(letters.length())));
      }
      return out.toString();
   }

   /** Listens on the wanted port, or on one of the next few when that one is taken. */
   private static ServerSocket bind(int wanted) throws IOException {
      IOException last = null;
      for (int candidate = wanted; candidate < wanted + 10 && candidate <= 65535; candidate++) {
         ServerSocket server = new ServerSocket();
         try {
            server.setReuseAddress(true);
            server.bind(lan ? new InetSocketAddress(candidate) : new InetSocketAddress(InetAddress.getLoopbackAddress(), candidate), 16);
            return server;
         } catch (BindException e) {
            last = e;
            server.close();
         }
      }
      throw last != null ? last : new IOException("no port to listen on");
   }

   // ---------------------------------------------------------------- The web server

   private static void accept(ServerSocket server) {
      while (!server.isClosed()) {
         try {
            Socket socket = server.accept();
            try {
               WORKERS.execute(() -> serve(socket));
            } catch (RejectedExecutionException e) {
               socket.close();
            }
         } catch (IOException e) {
            if (server.isClosed()) {
               return;
            }
            try {
               Thread.sleep(200L);
            } catch (InterruptedException interrupted) {
               return;
            }
         }
      }
   }

   private static void serve(Socket socket) {
      try (socket) {
         // The whole request has five seconds, so a client that trickles bytes cannot hold a worker.
         socket.setSoTimeout(2000);
         long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
         socket.setTcpNoDelay(true);
         InputStream in = socket.getInputStream();
         OutputStream out = socket.getOutputStream();
         byte[] head = readHead(in, deadline);
         if (head == null) {
            return;
         }
         String[] lines = new String(head, StandardCharsets.ISO_8859_1).split("\r\n");
         String[] request = lines[0].split(" ");
         if (request.length != 3) {
            send(out, 400, "text/plain; charset=utf-8", "Bad request".getBytes(StandardCharsets.UTF_8));
            return;
         }
         Map<String, String> headers = new HashMap<>();
         for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
               headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
            }
         }
         String method = request[0];
         String target = request[1];
         int question = target.indexOf('?');
         String path = question < 0 ? target : target.substring(0, question);
         Map<String, String> query = form(question < 0 ? "" : target.substring(question + 1));

         byte[] body = new byte[0];
         if (method.equals("POST")) {
            int length;
            try {
               length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (NumberFormatException e) {
               length = -1;
            }
            if (length < 0 || length > MAX_BODY_BYTES) {
               send(out, 413, "text/plain; charset=utf-8", "Too large".getBytes(StandardCharsets.UTF_8));
               return;
            }
            body = new byte[length];
            for (int read = 0; read < length; ) {
               int count = System.nanoTime() < deadline ? in.read(body, read, length - read) : -1;
               if (count < 0) {
                  return;
               }
               read += count;
            }
         } else if (!method.equals("GET")) {
            send(out, 405, "text/plain; charset=utf-8", "Not allowed".getBytes(StandardCharsets.UTF_8));
            return;
         }

         if ("cross-site".equals(headers.get("sec-fetch-site")) && !path.equals("/")) {
            // Another website is asking, through this browser: no.
            send(out, 403, "text/plain; charset=utf-8", "Not allowed".getBytes(StandardCharsets.UTF_8));
            return;
         }
         if (!allowed(socket.getInetAddress(), headers, query)) {
            send(out, 403, "text/plain; charset=utf-8",
               ("This page needs its key. On the computer that runs the game, open http://localhost:" + port
                  + "/ and use the phone link shown at the bottom.").getBytes(StandardCharsets.UTF_8));
            return;
         }

         if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
            send(out, 200, "text/html; charset=utf-8", page);
         } else if (method.equals("GET") && path.equals("/api/status")) {
            long since = 0L;
            try {
               since = Long.parseLong(query.getOrDefault("since", "0"));
            } catch (NumberFormatException e) {
               // From the start, then.
            }
            if ("1".equals(query.get("live"))) {
               screenWantedAt = System.nanoTime();
            }
            send(out, 200, "application/json; charset=utf-8", statusJson(since).getBytes(StandardCharsets.UTF_8));
         } else if (method.equals("GET") && path.equals("/api/screen.png")) {
            screenWantedAt = System.nanoTime();
            byte[] picture = screen;
            if (picture == null) {
               send(out, 204, "image/png", new byte[0]);
            } else {
               send(out, 200, "image/png", picture);
            }
         } else if (method.equals("POST") && path.equals("/api/command")) {
            if (!"1".equals(headers.get("x-autofish"))) {
               // Only the page's own script sets this; a form on another website cannot.
               send(out, 403, "text/plain; charset=utf-8", "Not allowed".getBytes(StandardCharsets.UTF_8));
               return;
            }
            Map<String, String> fields = form(new String(body, StandardCharsets.UTF_8));
            String name = fields.getOrDefault("name", "");
            if (!COMMANDS.contains(name)) {
               send(out, 400, "application/json; charset=utf-8", "{\"ok\":false}".getBytes(StandardCharsets.UTF_8));
               return;
            }
            if (QUEUE.size() < 32) {
               QUEUE.add(new Command(name, clean(fields.getOrDefault("text", ""))));
            }
            send(out, 200, "application/json; charset=utf-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
         } else {
            send(out, 404, "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8));
         }
      } catch (IOException e) {
         // The browser went away: nothing to do.
      } catch (RuntimeException e) {
         LOGGER.debug("Control page request failed", e);
      }
   }

   /** The request line and headers, or null when the browser sent nothing usable. */
   private static byte[] readHead(InputStream in, long deadline) throws IOException {
      ByteArrayOutputStream head = new ByteArrayOutputStream(512);
      int matched = 0;
      while (head.size() < MAX_HEADER_BYTES && System.nanoTime() < deadline) {
         int b = in.read();
         if (b < 0) {
            return null;
         }
         head.write(b);
         if (b == (matched % 2 == 0 ? '\r' : '\n')) {
            if (++matched == 4) {
               return head.toByteArray();
            }
         } else {
            matched = b == '\r' ? 1 : 0;
         }
      }
      return null;
   }

   /**
    * The key lets anyone in. Without it, only a browser on this computer that asked for this
    * computer by name gets in: a website that points its own name at 127.0.0.1 does not.
    */
   static boolean allowed(InetAddress from, Map<String, String> headers, Map<String, String> query) {
      String given = headers.getOrDefault("x-key", query.getOrDefault("key", ""));
      if (!given.isEmpty() && !key.isEmpty()
         && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8))) {
         return true;
      }
      if (!from.isLoopbackAddress()) {
         return false;
      }
      String host = headers.getOrDefault("host", "").toLowerCase(Locale.ROOT);
      if (host.startsWith("[")) {
         int end = host.indexOf(']');
         host = end < 0 ? host : host.substring(0, end + 1);
      } else if (host.indexOf(':') >= 0) {
         host = host.substring(0, host.indexOf(':'));
      }
      return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
   }

   private static Map<String, String> form(String text) {
      Map<String, String> fields = new HashMap<>();
      for (String pair : text.split("&")) {
         int equals = pair.indexOf('=');
         if (equals > 0) {
            try {
               fields.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                  URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
               // A broken escape: leave the field out.
            }
         }
      }
      return fields;
   }

   /** Chat text the server will accept: one line, no control or formatting characters, 256 at most. */
   static String clean(String text) {
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < text.length() && out.length() < 256; i++) {
         char c = text.charAt(i);
         if (c < ' ') {
            out.append(' ');
         } else if (c != 127 && c != '§') {
            out.append(c);
         }
      }
      return out.toString().strip();
   }

   private static void send(OutputStream out, int code, String type, byte[] body) throws IOException {
      String reason = switch (code) {
         case 200 -> "OK";
         case 204 -> "No Content";
         case 400 -> "Bad Request";
         case 403 -> "Forbidden";
         case 404 -> "Not Found";
         case 405 -> "Method Not Allowed";
         case 413 -> "Content Too Large";
         default -> "Error";
      };
      StringBuilder head = new StringBuilder();
      head.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
      head.append("Content-Type: ").append(type).append("\r\n");
      head.append("Content-Length: ").append(body.length).append("\r\n");
      head.append("Connection: close\r\n");
      head.append("Cache-Control: no-store\r\n");
      head.append("X-Content-Type-Options: nosniff\r\n");
      head.append("Referrer-Policy: no-referrer\r\n");
      head.append("Cross-Origin-Resource-Policy: same-origin\r\n");
      head.append("X-Frame-Options: DENY\r\n");
      if (type.startsWith("text/html")) {
         head.append("Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline';"
            + " img-src 'self' blob:; connect-src 'self'; base-uri 'none'; form-action 'none'\r\n");
      }
      head.append("\r\n");
      out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
      out.write(body);
      out.flush();
   }

   // ---------------------------------------------------------------- What the page is told

   private static String statusJson(long since) {
      Json json = new Json();
      json.put("now", System.currentTimeMillis());
      long at = statusAt;
      json.put("age", at == 0L ? -1L : (System.nanoTime() - at) / 1_000_000L);
      json.raw("status", status);

      StringBuilder log = new StringBuilder("[");
      long last;
      synchronized (LOG) {
         last = logId;
         // The game started again since this page last asked: send everything.
         long from = since > logId ? 0L : since;
         boolean first = true;
         for (LogEntry entry : LOG) {
            if (entry.id() > from) {
               if (!first) {
                  log.append(',');
               }
               first = false;
               log.append(new Json().put("id", entry.id()).put("time", entry.time()).put("kind", entry.kind()).put("text", entry.text()).end());
            }
         }
      }
      json.raw("log", log.append(']').toString());
      json.put("last", last);
      json.put("frame", screenFrame);
      json.put("screenError", screenError);
      json.put("local", localUrl());
      String address = lan ? lanAddress() : null;
      json.put("phone", address == null ? null : "http://" + address + ":" + port + "/?key=" + key);
      return json.end();
   }

   /** This computer's address on the home network, or null. Looked up again every half minute. */
   private static String lanAddress() {
      long now = System.nanoTime();
      if (lanAddressAt != 0L && now - lanAddressAt < TimeUnit.SECONDS.toNanos(30L)) {
         return lanAddress;
      }
      String found = null;
      boolean siteLocal = false;
      // The address this computer uses to reach the internet is the one on the home network; a
      // virtual machine or VPN adapter would come up first in the list below. No packet is sent.
      try (DatagramSocket probe = new DatagramSocket()) {
         probe.connect(new InetSocketAddress("192.0.2.1", 9));
         InetAddress local = probe.getLocalAddress();
         if (local instanceof Inet4Address && !local.isAnyLocalAddress() && !local.isLoopbackAddress() && !local.isLinkLocalAddress()) {
            found = local.getHostAddress();
            siteLocal = true;
         }
      } catch (Exception e) {
         // No route out: look through the adapters instead.
      }
      try {
         for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp() || network.isLoopback() || network.isVirtual()) {
               continue;
            }
            for (InetAddress address : Collections.list(network.getInetAddresses())) {
               if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                  // A home network address (192.168.x.x and the like) first, any other one failing that.
                  if (address.isSiteLocalAddress() && !siteLocal) {
                     found = address.getHostAddress();
                     siteLocal = true;
                  } else if (found == null) {
                     found = address.getHostAddress();
                  }
               }
            }
         }
      } catch (Exception e) {
         // No network to list: there is no phone link, then.
      }
      lanAddress = found;
      lanAddressAt = now;
      return found;
   }

   /** A JSON object, written field by field. */
   static final class Json {
      private final StringBuilder out = new StringBuilder("{");

      private StringBuilder name(String name) {
         if (this.out.length() > 1) {
            this.out.append(',');
         }
         return quote(this.out, name).append(':');
      }

      Json put(String name, String value) {
         StringBuilder field = this.name(name);
         if (value == null) {
            field.append("null");
         } else {
            quote(field, value);
         }
         return this;
      }

      Json put(String name, long value) {
         this.name(name).append(value);
         return this;
      }

      Json put(String name, double value) {
         this.name(name).append(Double.isFinite(value) ? Double.toString(Math.round(value * 10.0) / 10.0) : "null");
         return this;
      }

      Json put(String name, boolean value) {
         this.name(name).append(value);
         return this;
      }

      Json raw(String name, String json) {
         this.name(name).append(json);
         return this;
      }

      String end() {
         return this.out + "}";
      }

      private static StringBuilder quote(StringBuilder out, String text) {
         out.append('"');
         for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
               case '"' -> out.append("\\\"");
               case '\\' -> out.append("\\\\");
               case '\n' -> out.append("\\n");
               case '\r' -> out.append("\\r");
               case '\t' -> out.append("\\t");
               default -> {
                  if (c < ' ' || c == '<' || c == '>' || c == '&' || c == 0x2028 || c == 0x2029 || Character.isSurrogate(c) && !validPair(text, i)) {
                     out.append(String.format("\\u%04x", (int)c));
                  } else {
                     out.append(c);
                  }
               }
            }
         }
         return out.append('"');
      }

      /** Whether the surrogate at {@code i} is half of a proper pair. */
      private static boolean validPair(String text, int i) {
         char c = text.charAt(i);
         if (Character.isHighSurrogate(c)) {
            return i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1));
         }
         return i > 0 && Character.isHighSurrogate(text.charAt(i - 1));
      }
   }

   // ---------------------------------------------------------------- Pictures

   /** A PNG file from 0xRRGGBB pixels. */
   static byte[] png(int width, int height, int[] rgb) throws IOException {
      byte[] raw = new byte[(width * 3 + 1) * height];
      int at = 0;
      for (int y = 0; y < height; y++) {
         // Each row holds the difference from the pixel to its left, which packs smaller.
         raw[at++] = 1;
         int r = 0;
         int g = 0;
         int b = 0;
         for (int x = 0; x < width; x++) {
            int pixel = rgb[y * width + x];
            int red = pixel >> 16 & 0xFF;
            int green = pixel >> 8 & 0xFF;
            int blue = pixel & 0xFF;
            raw[at++] = (byte)(red - r);
            raw[at++] = (byte)(green - g);
            raw[at++] = (byte)(blue - b);
            r = red;
            g = green;
            b = blue;
         }
      }
      Deflater deflater = new Deflater(4);
      ByteArrayOutputStream packed = new ByteArrayOutputStream(raw.length / 3);
      try {
         deflater.setInput(raw);
         deflater.finish();
         byte[] buffer = new byte[16384];
         while (!deflater.finished()) {
            packed.write(buffer, 0, deflater.deflate(buffer));
         }
      } finally {
         deflater.end();
      }

      ByteArrayOutputStream out = new ByteArrayOutputStream(packed.size() + 64);
      out.write(new byte[]{(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
      byte[] header = new byte[13];
      putInt(header, 0, width);
      putInt(header, 4, height);
      header[8] = 8;
      header[9] = 2;
      chunk(out, "IHDR", header);
      chunk(out, "IDAT", packed.toByteArray());
      chunk(out, "IEND", new byte[0]);
      return out.toByteArray();
   }

   private static void chunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
      byte[] name = type.getBytes(StandardCharsets.US_ASCII);
      byte[] number = new byte[4];
      putInt(number, 0, data.length);
      out.write(number);
      out.write(name);
      out.write(data);
      CRC32 crc = new CRC32();
      crc.update(name);
      crc.update(data);
      putInt(number, 0, (int)crc.getValue());
      out.write(number);
   }

   private static void putInt(byte[] into, int at, int value) {
      into[at] = (byte)(value >>> 24);
      into[at + 1] = (byte)(value >>> 16);
      into[at + 2] = (byte)(value >>> 8);
      into[at + 3] = (byte)value;
   }
}
