package io.github.worldautofish.cloud;

// End-to-end test of the mod's networking code (CloudLink with CloudConfig, EventBuffer and
// ProfitTracker, wired as CloudBridge.init wires them) against a REAL, running backend.
// Plain Java, no game classes. NOT run by mod/build.sh: it needs a backend and an owner account.
//
// Usage (after mod/build.sh <classes> <testclasses>, from the folder that holds the deps folder,
// because the classpath entries are relative to it):
//
//   E2E_USERNAME=owner E2E_PASSWORD=... [E2E_SETUP_TOKEN=...] \
//   java [-De2e.dir=<work dir>] -cp <classes>:<testclasses>:$(cat deps/cp.txt) \
//        io.github.worldautofish.cloud.EndToEnd http://127.0.0.1:8091
//
// Use a FRESH backend database: the test pairs a new device and checks totals from zero. With
// E2E_SETUP_TOKEN the owner account is created first when the backend still needs setting up.
// The link talks to the backend through a small TCP relay inside this program, so the test can
// cut connections, hold back the backend's answers and take the address offline. Prints a PASS or
// FAIL line per check, then "ALL PASSED" (exit 0) or the number of failures (exit 1). The device
// token and the session cookie are never printed.

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;

public final class EndToEnd {
   static int fails;
   static int checks;
   static final List<String> LOG = Collections.synchronizedList(new ArrayList<>());

   static String backend;
   static Dash dash;
   static Relay relay;
   static Path cloudDir;
   static Mod mod;
   static String deviceId;
   static volatile String gameStatus = "fishing";
   static volatile String gameIsland = "Sakura Island";

   // ---------------------------------------------------------------- Checks

   static void check(String what, Object got, Object want) {
      boolean ok = Objects.equals(got, want);
      checks++;
      if (!ok) {
         fails++;
      }
      System.out.println((ok ? "PASS " : "FAIL ") + what + " -> " + got + (ok ? "" : " (wanted " + want + ")"));
   }

   static void yes(String what, boolean ok) {
      check(what, ok, true);
   }

   static void failed(String what, Throwable e) {
      checks++;
      fails++;
      System.out.println("FAIL " + what + " threw " + e);
   }

   static boolean eventually(BooleanSupplier condition, long timeoutMs) {
      long end = System.nanoTime() + timeoutMs * 1_000_000L;
      while (System.nanoTime() < end) {
         if (safe(condition)) {
            return true;
         }
         pause(50L);
      }
      return safe(condition);
   }

   static boolean safe(BooleanSupplier condition) {
      try {
         return condition.getAsBoolean();
      } catch (RuntimeException e) {
         return false;
      }
   }

   /** True when the condition holds for the whole time. */
   static boolean holds(BooleanSupplier condition, long ms) {
      long end = System.nanoTime() + ms * 1_000_000L;
      while (System.nanoTime() < end) {
         if (!safe(condition)) {
            return false;
         }
         pause(50L);
      }
      return safe(condition);
   }

   static void pause(long ms) {
      try {
         Thread.sleep(ms);
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
      }
   }

   interface Step {
      void run() throws Exception;
   }

   static void step(String name, Step body) {
      System.out.println();
      System.out.println("== " + name);
      int before = fails;
      try {
         body.run();
      } catch (Throwable e) {
         failed(name, e);
      }
      System.out.println("== " + name + ": " + (fails == before ? "PASSED" : "FAILED (" + (fails - before) + ")"));
   }

   // ---------------------------------------------------------------- The dashboard, over HTTP

   /** A signed-in dashboard user: the cookie of the sign-in and the CSRF header on every change. */
   static final class Dash {
      final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
      final String base;
      private String cookie;

      Dash(String base) {
         this.base = base;
      }

      record Answer(int status, String contentType, byte[] body) {
         String text() {
            return new String(this.body, StandardCharsets.UTF_8);
         }

         JsonObject json() {
            JsonElement element = JsonParser.parseString(this.text());
            return element.isJsonObject() ? element.getAsJsonObject() : null;
         }
      }

      Answer send(String method, String path, JsonObject body) throws IOException, InterruptedException {
         HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(this.base + path)).timeout(Duration.ofSeconds(15));
         if (this.cookie != null) {
            request.header("Cookie", this.cookie);
         }
         if (!method.equals("GET")) {
            request.header("X-Requested-With", "autofish");
         }
         if (body != null) {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
         } else {
            request.method(method, HttpRequest.BodyPublishers.noBody());
         }
         HttpResponse<byte[]> response = this.http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
         for (String set : response.headers().allValues("set-cookie")) {
            if (set.startsWith("autofish_session=")) {
               this.cookie = set.substring(0, set.indexOf(';') < 0 ? set.length() : set.indexOf(';'));
            }
         }
         return new Answer(response.statusCode(), response.headers().firstValue("content-type").orElse(""), response.body());
      }

      JsonObject get(String path) {
         try {
            Answer answer = this.send("GET", path, null);
            if (answer.status != 200) {
               throw new IllegalStateException("GET " + path + " answered " + answer.status + ": " + answer.text());
            }
            return answer.json();
         } catch (IOException e) {
            throw new IllegalStateException("GET " + path + " failed: " + e);
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
         }
      }

      JsonObject call(String method, String path, JsonObject body, int expected) throws IOException, InterruptedException {
         Answer answer = this.send(method, path, body);
         if (answer.status != expected) {
            throw new IllegalStateException(method + " " + path + " answered " + answer.status + " (wanted " + expected + "): " + answer.text());
         }
         return answer.json();
      }

      void signIn(String username, String password, String setupToken) throws Exception {
         JsonObject me = this.get("/api/auth/me");
         JsonObject body = new JsonObject();
         body.addProperty("username", username);
         body.addProperty("password", password);
         if (me.get("setupNeeded").getAsBoolean()) {
            if (setupToken == null) {
               throw new IllegalStateException("The backend has no owner account yet; set E2E_SETUP_TOKEN.");
            }
            body.addProperty("setupToken", setupToken);
            this.call("POST", "/api/auth/setup", body, 200);
         } else {
            this.call("POST", "/api/auth/login", body, 200);
         }
         if (this.cookie == null) {
            throw new IllegalStateException("The sign-in set no session cookie.");
         }
      }
   }

   // ---------------------------------------------------------------- A relay between the link and the backend

   /**
    * A TCP relay on 127.0.0.1: the link connects to it, it connects to the backend. It can cut every
    * connection, swallow what the backend sends (so acknowledgements are lost while the backend
    * stores the events), and stop listening altogether (the address goes dead).
    */
   static final class Relay {
      final int port;
      final InetSocketAddress upstream;
      final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
      volatile ServerSocket server;
      volatile boolean holdDownstream;
      volatile int accepted;

      Relay(String host, int upstreamPort) throws IOException {
         this.upstream = new InetSocketAddress(host, upstreamPort);
         ServerSocket s = new ServerSocket();
         s.setReuseAddress(true);
         s.bind(new InetSocketAddress("127.0.0.1", 0));
         this.port = s.getLocalPort();
         this.listen(s);
      }

      private void listen(ServerSocket s) {
         this.server = s;
         Thread thread = new Thread(() -> {
            while (!s.isClosed()) {
               Socket client;
               try {
                  client = s.accept();
               } catch (IOException e) {
                  return;
               }
               this.accepted++;
               Socket up = new Socket();
               try {
                  up.connect(this.upstream, 5000);
               } catch (IOException e) {
                  close(client);
                  continue;
               }
               this.sockets.add(client);
               this.sockets.add(up);
               this.pump(client, up, false);
               this.pump(up, client, true);
            }
         }, "relay accept");
         thread.setDaemon(true);
         thread.start();
      }

      private void pump(Socket from, Socket to, boolean downstream) {
         Thread thread = new Thread(() -> {
            byte[] buf = new byte[16384];
            try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
               int n;
               while ((n = in.read(buf)) > 0) {
                  if (downstream && this.holdDownstream) {
                     continue;
                  }
                  out.write(buf, 0, n);
                  out.flush();
               }
            } catch (IOException e) {
               // The other side or cut() closed it.
            } finally {
               close(from);
               close(to);
               this.sockets.remove(from);
               this.sockets.remove(to);
            }
         }, "relay pump");
         thread.setDaemon(true);
         thread.start();
      }

      private static void close(Socket socket) {
         try {
            socket.close();
         } catch (IOException e) {
            // Gone already.
         }
      }

      /** Closes every connection (both sides); the relay keeps listening. */
      void cut() {
         for (Socket socket : List.copyOf(this.sockets)) {
            close(socket);
         }
         this.sockets.clear();
      }

      /** The address goes dead: no listener, no connection. */
      void goDark() throws IOException {
         this.server.close();
         this.cut();
      }

      void goLive() throws IOException {
         ServerSocket s = new ServerSocket();
         s.setReuseAddress(true);
         s.bind(new InetSocketAddress("127.0.0.1", this.port));
         this.listen(s);
      }

      String url() {
         return "http://127.0.0.1:" + this.port;
      }
   }

   // ---------------------------------------------------------------- The mod's side, as CloudBridge.init wires it

   static final class Mod {
      final CloudConfig config;
      final EventBuffer buffer;
      final ProfitTracker tracker;
      final CloudLink link;

      /** Like CloudBridge.init: config, event buffer, profit tracker, link; the tracker writes on the link's disk thread. */
      Mod(Path cloud) throws IOException {
         Files.createDirectories(cloud);
         long now = System.currentTimeMillis();
         this.config = CloudConfig.load(cloud.resolve(CloudConfig.FILE_NAME));
         this.buffer = EventBuffer.open(cloud.resolve(EventBuffer.FILE_NAME));
         this.tracker = ProfitTracker.open(cloud.resolve(ProfitTracker.FILE_NAME), now);
         this.link = new CloudLink(this.config, this.buffer, "e2e-test", this.tracker.trackerId());
         this.tracker.setWriter(this.link.diskExecutor());
         this.tracker.setEarningsSource(this.link.settings().earningsSource());
         CloudLink link = this.link;
         // CloudBridge.TrackerListener with CloudState.sample: the tracker's news become events.
         this.tracker.setListener(new ProfitTracker.Listener() {
            @Override
            public void sample(ProfitTracker.Sample sample) {
               JsonObject json = sample.toJson();
               json.addProperty("status", gameStatus);
               json.addProperty("island", gameIsland);
               json.addProperty("invUsed", 12);
               json.addProperty("invTotal", 36);
               link.event("sample", sample.ts(), json);
            }

            @Override
            public void session(ProfitTracker.SessionRecord record) {
               link.event("session", record.ts(), record.toEventJson());
            }

            @Override
            public void activity(ProfitTracker.Activity activity) {
               link.event("activity", activity.ts(), activity.toJson());
            }
         });
         this.link.start();
      }

      /** Like CloudBridge.shutdown: the statistics are written, then the link closes. */
      void close() {
         long now = System.currentTimeMillis();
         if (this.tracker.sessionOpen()) {
            this.tracker.endSession(now, "Minecraft closed");
         }
         this.tracker.flush(now);
         this.link.close(3000L);
      }

      CloudLink.State state() {
         return this.link.status().state();
      }

      long activity(String kind, String text) {
         JsonObject json = new JsonObject();
         json.addProperty("kind", kind);
         json.addProperty("level", "info");
         json.addProperty("text", text);
         json.add("extra", new JsonObject());
         return this.link.event("activity", json);
      }

      /** A scoreboard reading as the game feeds it: the same value on two ticks in a row. */
      void read(String money, String tokens) {
         for (int i = 0; i < 2; i++) {
            this.tracker.reading(System.currentTimeMillis(), new BigDecimal(money), new BigDecimal(tokens));
         }
      }

      /** The state snapshot of PROTOCOL.md section 3, built as CloudState.state builds it. */
      JsonObject state(boolean inWorld, String server, String status, String island) {
         long now = System.currentTimeMillis();
         JsonObject json = new JsonObject();
         json.addProperty("inWorld", inWorld);
         json.addProperty("server", server);
         json.addProperty("player", inWorld ? "E2ETester" : null);
         JsonObject m = new JsonObject();
         m.addProperty("enabled", !"off".equals(status));
         m.addProperty("status", status);
         m.addProperty("detail", "E2E " + status);
         m.addProperty("message", "E2E message");
         m.addProperty("messageAt", now);
         m.add("error", JsonNull.INSTANCE);
         json.add("mod", m);
         json.addProperty("island", inWorld ? island : null);
         json.addProperty("islandKind", inWorld ? "shore" : null);
         if (inWorld) {
            JsonObject inventory = new JsonObject();
            inventory.addProperty("used", 12);
            inventory.addProperty("total", 36);
            inventory.addProperty("free", 24);
            inventory.addProperty("fish", 3);
            json.add("inventory", inventory);
         } else {
            json.add("inventory", JsonNull.INSTANCE);
         }
         ProfitTracker.SessionRecord session = this.tracker.session(now);
         json.add("session", session == null ? JsonNull.INSTANCE : session.toStateJson());
         json.add("totals", this.tracker.totals().toJson());
         json.add("lastCatchAt", JsonNull.INSTANCE);
         JsonObject shots = new JsonObject();
         shots.addProperty("auto", true);
         shots.addProperty("intervalSec", this.link.settings().screenshotIntervalSec());
         shots.add("lastAt", JsonNull.INSTANCE);
         json.add("screenshots", shots);
         json.add("scoreboard", JsonNull.INSTANCE);
         return json;
      }
   }

   static Mod restart() throws IOException {
      mod.close();
      mod = new Mod(cloudDir);
      return mod;
   }

   // ---------------------------------------------------------------- Reading the dashboard

   static List<JsonObject> items(JsonObject page) {
      List<JsonObject> out = new ArrayList<>();
      for (JsonElement element : page.getAsJsonArray("items")) {
         out.add(element.getAsJsonObject());
      }
      return out;
   }

   static String enc(String text) {
      return java.net.URLEncoder.encode(text, StandardCharsets.UTF_8);
   }

   /** Every line of a history list (activity or chat) that matches the search text, paging back through it. */
   static List<JsonObject> history(String path, String search) {
      List<JsonObject> out = new ArrayList<>();
      String before = null;
      for (int pages = 0; pages < 100; pages++) {
         JsonObject page = dash.get(path + "?limit=200&q=" + enc(search) + (before == null ? "" : "&before=" + enc(before)));
         out.addAll(items(page));
         before = str(page, "nextBefore");
         if (before == null) {
            break;
         }
      }
      return out;
   }

   /** Activity lines of the mod whose text starts with the prefix, oldest first (by row id). */
   static List<JsonObject> activityLines(String prefix) {
      List<JsonObject> out = new ArrayList<>();
      for (JsonObject item : history("/api/activity", prefix)) {
         if (item.get("text").getAsString().startsWith(prefix)) {
            out.add(item);
         }
      }
      out.sort((a, b) -> Long.compare(Long.parseLong(a.get("id").getAsString()), Long.parseLong(b.get("id").getAsString())));
      return out;
   }

   static List<String> texts(List<JsonObject> lines) {
      List<String> out = new ArrayList<>();
      for (JsonObject line : lines) {
         out.add(line.get("text").getAsString());
      }
      return out;
   }

   static JsonObject command(String id) {
      for (JsonObject item : items(dash.get("/api/commands?limit=200"))) {
         if (item.get("id").getAsString().equals(id)) {
            return item;
         }
      }
      return null;
   }

   static String commandStatus(String id) {
      JsonObject c = command(id);
      return c == null ? null : c.get("status").getAsString();
   }

   static JsonObject postCommand(String type, JsonObject args) throws Exception {
      JsonObject body = new JsonObject();
      body.addProperty("type", type);
      if (args != null) {
         body.add("args", args);
      }
      return dash.call("POST", "/api/commands", body, 201).getAsJsonObject("command");
   }

   static RemoteCommand awaitCommand(long timeoutMs) {
      long end = System.nanoTime() + timeoutMs * 1_000_000L;
      while (System.nanoTime() < end) {
         RemoteCommand command = mod.link.pollCommand();
         if (command != null) {
            return command;
         }
         pause(20L);
      }
      return mod.link.pollCommand();
   }

   static JsonObject summary() {
      return dash.get("/api/analytics/summary?from=first").getAsJsonObject("totals");
   }

   static String str(JsonObject json, String key) {
      JsonElement element = json == null ? null : json.get(key);
      return element == null || element.isJsonNull() ? null : element.getAsString();
   }

   static JsonObject session(String sessionId) {
      for (JsonObject item : items(dash.get("/api/sessions?limit=200"))) {
         if (item.get("id").getAsString().equals(sessionId)) {
            return item;
         }
      }
      return null;
   }

   static boolean drained() {
      return mod.buffer.size() == 0;
   }

   static boolean connected() {
      return mod.state() == CloudLink.State.CONNECTED;
   }

   // ---------------------------------------------------------------- The test

   public static void main(String[] args) throws Exception {
      if (args.length != 1) {
         System.out.println("Usage: EndToEnd <backend url>, with E2E_USERNAME and E2E_PASSWORD set");
         System.exit(2);
      }
      backend = args[0].endsWith("/") ? args[0].substring(0, args[0].length() - 1) : args[0];
      String username = System.getenv("E2E_USERNAME");
      String password = System.getenv("E2E_PASSWORD");
      if (username == null || password == null) {
         System.out.println("Set E2E_USERNAME and E2E_PASSWORD (the owner account; with E2E_SETUP_TOKEN it is created when missing).");
         System.exit(2);
      }
      String given = System.getProperty("e2e.dir");
      Path work = given != null ? Path.of(given) : Files.createTempDirectory("autofish-e2e");
      cloudDir = work.resolve("config").resolve("world_autofish").resolve("cloud");
      CloudLog.setSink((level, message) -> {
         LOG.add(level + " " + message);
         System.out.println("  [link " + level + "] " + message);
      });
      Thread watchdog = new Thread(() -> {
         pause(420_000L);
         System.out.println("FAIL the end-to-end test did not finish in seven minutes");
         Runtime.getRuntime().halt(2);
      }, "watchdog");
      watchdog.setDaemon(true);
      watchdog.start();

      URI uri = URI.create(backend);
      relay = new Relay(uri.getHost(), uri.getPort() < 0 ? 80 : uri.getPort());
      dash = new Dash(backend);
      System.out.println("Backend " + backend + ", relay on port " + relay.port + ", files in " + work);
      dash.signIn(username, password, System.getenv("E2E_SETUP_TOKEN"));
      yes("signed in to the dashboard", true);
      mod = new Mod(cloudDir);
      String[] token = new String[1];

      step("1. Pairing", () -> {
         check("backend address taken", mod.link.setBackendUrl(relay.url()), null);
         check("not switched on before pairing", mod.state(), CloudLink.State.DISABLED);
         CloudLink.Result malformed = mod.link.pair("12", "E2E PC").get(5, TimeUnit.SECONDS);
         yes("a malformed code is refused locally", !malformed.ok());
         CloudLink.Result wrong = mod.link.pair("ZZZZ-ZZZZ", "E2E PC").get(20, TimeUnit.SECONDS);
         yes("a wrong code fails", !wrong.ok());
         check("the wrong code's message", wrong.message(), "That pairing code is not valid or has expired.");
         check("not paired after the wrong code", mod.config.paired(), false);
         JsonObject code = dash.call("POST", "/api/devices/pairing-codes", new JsonObject(), 200);
         String shown = code.get("code").getAsString();
         yes("the dashboard made a code XXXX-XXXX", shown.matches("[A-Z2-9]{4}-[A-Z2-9]{4}"));
         // Typed in lower case and without the dash: the mod normalizes it.
         CloudLink.Result paired = mod.link.pair(shown.toLowerCase().replace("-", ""), "E2E PC").get(20, TimeUnit.SECONDS);
         yes("pairing with the dashboard's code works: " + paired.message(), paired.ok());
         check("paired", mod.config.paired(), true);
         check("switched on by pairing", mod.config.enabled(), true);
         deviceId = mod.config.deviceId();
         JsonObject device = dash.get("/api/devices").getAsJsonArray("devices").get(0).getAsJsonObject();
         check("the dashboard lists the device", str(device, "id"), deviceId);
         check("with its name", str(device, "name"), "E2E PC");
         check("and the mod's version", str(device, "modVersion"), "e2e-test");
         token[0] = mod.config.token();
         JsonObject again = new JsonObject();
         again.addProperty("code", shown);
         again.addProperty("name", "Second");
         Dash.Answer reuse = dash.send("POST", "/api/device/pair", again);
         check("the code works only once", reuse.status(), 404);
      });

      step("2. Connecting and the state snapshot", () -> {
         yes("the link connects", eventually(EndToEnd::connected, 15_000L));
         yes("the dashboard shows the device online", eventually(() -> {
            JsonObject device = dash.get("/api/devices").getAsJsonArray("devices").get(0).getAsJsonObject();
            return device.get("online").getAsBoolean();
         }, 5_000L));
         mod.link.publishState(mod.state(true, "play.pinkprison.net", "fishing", "Sakura Island"));
         yes("the overview shows the state", eventually(() -> {
            JsonObject state = dash.get("/api/overview").getAsJsonObject("state");
            return state != null && state.get("inWorld").getAsBoolean() && "play.pinkprison.net".equals(str(state, "server"))
               && "fishing".equals(str(state.getAsJsonObject("mod"), "status")) && "Sakura Island".equals(str(state, "island"));
         }, 8_000L));
         JsonObject overview = dash.get("/api/overview");
         check("for this device", str(overview.getAsJsonObject("device"), "id"), deviceId);
         mod.link.publishState(mod.state(true, "play.pinkprison.net", "selling", "Cherry Island"));
         yes("a changed state follows", eventually(() -> {
            JsonObject state = dash.get("/api/overview").getAsJsonObject("state");
            return "selling".equals(str(state.getAsJsonObject("mod"), "status")) && "Cherry Island".equals(str(state, "island"));
         }, 8_000L));
         mod.link.publishState(mod.state(false, null, "off", null));
         yes("leaving the world shows", eventually(() -> {
            JsonObject state = dash.get("/api/overview").getAsJsonObject("state");
            return !state.get("inWorld").getAsBoolean() && str(state, "server") == null && "off".equals(str(state.getAsJsonObject("mod"), "status"))
               && str(state, "island") == null;
         }, 8_000L));
         mod.link.publishState(mod.state(true, "play.pinkprison.net", "fishing", "Sakura Island"));
      });

      String[] firstSession = new String[1];
      step("3. Events: activity, sessions, samples, and no double counting", () -> {
         mod.activity("fishing_started", "E2E start: fishing started.");
         JsonObject chat = new JsonObject();
         chat.addProperty("kind", "player");
         chat.addProperty("sender", "Steve");
         chat.addProperty("text", "[VIP] Steve: E2E chat hi there");
         JsonArray spans = new JsonArray();
         JsonObject vip = new JsonObject();
         vip.addProperty("text", "[VIP] ");
         vip.addProperty("color", "#55ffff");
         vip.addProperty("bold", true);
         spans.add(vip);
         JsonObject rest = new JsonObject();
         rest.addProperty("text", "Steve: E2E chat hi there");
         spans.add(rest);
         chat.add("spans", spans);
         yes("a chat line is taken", mod.link.event("chat", chat) > 0L);
         mod.tracker.freshConnection(System.currentTimeMillis());
         mod.read("1000000", "500");
         String sessionId = mod.tracker.startSession(System.currentTimeMillis());
         firstSession[0] = sessionId;
         mod.read("1005000", "520");
         // The game ticks the tracker all the time; 3 s of fishing.
         for (int i = 0; i < 15; i++) {
            mod.tracker.tick(System.currentTimeMillis(), true);
            pause(200L);
         }
         mod.tracker.tick(System.currentTimeMillis(), true);
         mod.tracker.caught(System.currentTimeMillis(), 4);
         mod.tracker.sold(System.currentTimeMillis(), 4);
         // The periodic session record (the tracker sends it every 60 s).
         mod.link.event("session", mod.tracker.session(System.currentTimeMillis()).toEventJson());
         mod.read("1012500", "545");
         pause(1100L);
         mod.tracker.endSession(System.currentTimeMillis(), "Stopped from the dashboard");
         mod.activity("fishing_stopped", "E2E start: fishing stopped.");
         yes("every event is acknowledged", eventually(EndToEnd::drained, 15_000L));
         JsonObject s = session(sessionId);
         yes("/api/sessions lists the session", s != null);
         check("its status", str(s, "status"), "ended");
         check("its money", str(s, "money"), "12500");
         check("its tokens", str(s, "tokens"), "45");
         check("its fish", s.get("fish").getAsLong(), 4L);
         check("its sold", s.get("sold").getAsLong(), 4L);
         check("its end reason", str(s, "endReason"), "Stopped from the dashboard");
         yes("its end time", str(s, "endedAt") != null);
         long activeSec = s.get("activeSec").getAsLong();
         yes("its active time (" + activeSec + " s) is the 3 s of fishing", activeSec >= 2L && activeSec <= 4L);
         check("its active time is the tracker's", activeSec, mod.tracker.lastSession(System.currentTimeMillis()).activeSec());
         JsonObject sum = dash.get("/api/analytics/summary?from=first");
         check("summary active time", sum.get("activeSec").getAsLong(), activeSec);
         check("summary fishing time is the tracker's lifetime fishing time", sum.getAsJsonObject("totals").get("fishingSec").getAsLong(),
            mod.tracker.totals().fishingSec());
         JsonObject t = summary();
         check("summary money", str(t, "money"), "12500");
         check("summary tokens", str(t, "tokens"), "45");
         check("summary fish", t.get("fish").getAsLong(), 4L);
         check("summary sold", t.get("sold").getAsLong(), 4L);
         check("summary sessions", dash.get("/api/analytics/summary?from=first").get("sessions").getAsLong(), 1L);
         check("overview lifetime money", str(dash.get("/api/overview").getAsJsonObject("lifetime"), "money"), "12500");
         check("activity lines arrived once, in order", texts(activityLines("E2E start:")),
            List.of("E2E start: fishing started.", "E2E start: fishing stopped."));
         List<JsonObject> chats = history("/api/chat", "E2E chat");
         check("the chat line arrived once", chats.size(), 1);
         JsonObject line = chats.isEmpty() ? new JsonObject() : chats.get(0);
         check("with its sender", str(line, "sender"), "Steve");
         check("its kind", str(line, "kind"), "player");
         JsonObject firstSpan = line.has("spans") && line.get("spans").isJsonArray() ? line.getAsJsonArray("spans").get(0).getAsJsonObject() : null;
         check("and its formatting", firstSpan == null ? null : str(firstSpan, "color") + " bold=" + str(firstSpan, "bold"), "#55ffff bold=true");

         // A resend: the backend stores the frame but its ack is lost, the connection breaks, and
         // the link sends the same events again on the next connection.
         relay.holdDownstream = true;
         int acceptedBefore = relay.accepted;
         mod.activity("command", "E2E resend: one line.");
         String second = mod.tracker.startSession(System.currentTimeMillis());
         mod.read("1020000", "600");
         mod.tracker.sold(System.currentTimeMillis(), 2);
         mod.tracker.endSession(System.currentTimeMillis(), "Stopped in game");
         yes("the backend stored the frame", eventually(() -> activityLines("E2E resend:").size() == 1, 10_000L));
         pause(500L);
         yes("but the mod got no ack", mod.buffer.size() > 0);
         int waiting = mod.buffer.size();
         relay.holdDownstream = false;
         relay.cut();
         yes("the link reconnects", eventually(() -> connected() && relay.accepted > acceptedBefore, 15_000L));
         yes("and sends the " + waiting + " events again until they are acknowledged", eventually(EndToEnd::drained, 20_000L));
         check("the resent activity line is stored once", activityLines("E2E resend:").size(), 1);
         JsonObject t2 = summary();
         check("summary money after the resend", str(t2, "money"), "20000");
         check("summary tokens after the resend", str(t2, "tokens"), "100");
         check("summary sold after the resend", t2.get("sold").getAsLong(), 6L);
         check("summary sessions after the resend", dash.get("/api/analytics/summary?from=first").get("sessions").getAsLong(), 2L);
         check("summary active time after the resend", dash.get("/api/analytics/summary?from=first").get("activeSec").getAsLong(), activeSec);
         JsonObject s2 = session(second);
         check("the second session's money", str(s2, "money"), "7500");

         // A crash after the backend stored a frame but before the ack reached the disk: the game
         // starts again with the old buffer file and sends the same events again.
         mod.link.stop();
         yes("the link stops", eventually(() -> mod.state() == CloudLink.State.DISABLED, 5_000L));
         mod.activity("island_changed", "E2E crash: island changed.");
         mod.tracker.islandChanged(System.currentTimeMillis());
         mod.buffer.flush();
         Path file = cloudDir.resolve(EventBuffer.FILE_NAME);
         Path copy = cloudDir.resolve("events-before-ack.jsonl");
         Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
         int queued = mod.buffer.size();
         mod.link.start();
         yes("the queued events are acknowledged", eventually(() -> drained() && activityLines("E2E crash:").size() == 1, 15_000L));
         mod.close();
         Files.copy(copy, file, StandardCopyOption.REPLACE_EXISTING);
         mod = new Mod(cloudDir);
         check("after the restart the old buffer holds the events again", mod.buffer.size(), queued);
         yes("the restarted link connects", eventually(EndToEnd::connected, 15_000L));
         yes("and its buffer drains", eventually(EndToEnd::drained, 15_000L));
         check("the activity line is still stored once", activityLines("E2E crash:").size(), 1);
         JsonObject t3 = summary();
         check("summary money after the restart", str(t3, "money"), "20000");
         check("summary sold after the restart", t3.get("sold").getAsLong(), 6L);
         check("summary sessions after the restart", dash.get("/api/analytics/summary?from=first").get("sessions").getAsLong(), 2L);
         mod.link.publishState(mod.state(true, "play.pinkprison.net", "fishing", "Sakura Island"));
      });

      step("4. Offline queueing", () -> {
         relay.goDark();
         yes("the link goes offline when the backend cannot be reached", eventually(() -> mod.state() == CloudLink.State.OFFLINE, 10_000L));
         List<String> want = new ArrayList<>();
         int taken = 0;
         for (int i = 1; i <= 120; i++) {
            String text = "E2E offline: line " + i + ".";
            want.add(text);
            taken += mod.activity("retry", text) > 0L ? 1 : 0;
            pause(2L);
         }
         check("120 activity lines queued while offline", taken, 120);
         // 50 long chat lines (about 7 KB each): more than one frame's 256 KB.
         List<String> wantChat = new ArrayList<>();
         int chatTaken = 0;
         for (int i = 1; i <= 50; i++) {
            String head = "E2E big chat " + (i < 10 ? "0" : "") + i + " ";
            wantChat.add(head);
            JsonObject big = new JsonObject();
            big.addProperty("kind", "system");
            big.add("sender", JsonNull.INSTANCE);
            big.addProperty("text", head + "x".repeat(7000));
            chatTaken += mod.link.event("chat", big) > 0L ? 1 : 0;
         }
         check("50 long chat lines queued", chatTaken, 50);
         // The game was restarted in step 3: a new connection reads the scoreboard's starting point first.
         mod.tracker.freshConnection(System.currentTimeMillis());
         mod.read("1020000", "600");
         String sessionId = mod.tracker.startSession(System.currentTimeMillis());
         mod.read("1021000", "610");
         mod.tracker.sold(System.currentTimeMillis(), 1);
         mod.tracker.endSession(System.currentTimeMillis(), "Disconnected from the server");
         pause(3_000L);
         yes("still offline after a few attempts", mod.state() != CloudLink.State.CONNECTED);
         yes("everything waits in the buffer", mod.buffer.size() >= 170);
         check("nothing of it reached the backend", activityLines("E2E offline:").size(), 0);
         relay.goLive();
         yes("the link comes back by itself", eventually(EndToEnd::connected, 70_000L));
         yes("and the buffer drains", eventually(EndToEnd::drained, 20_000L));
         List<JsonObject> lines = activityLines("E2E offline:");
         yes("every queued line (" + lines.size() + " of " + want.size() + ") arrived once, in order", texts(lines).equals(want));
         boolean ordered = true;
         for (int i = 1; i < lines.size(); i++) {
            ordered &= lines.get(i).get("ts").getAsLong() >= lines.get(i - 1).get("ts").getAsLong();
         }
         yes("with their times in order", ordered);
         List<JsonObject> chats = history("/api/chat", "E2E big chat");
         List<String> gotChat = new ArrayList<>();
         for (int i = chats.size() - 1; i >= 0; i--) {
            gotChat.add(str(chats.get(i), "text").substring(0, wantChat.get(0).length()));
         }
         yes("every long chat line (" + gotChat.size() + " of " + wantChat.size() + ") arrived once, in order", gotChat.equals(wantChat));
         JsonObject s = session(sessionId);
         check("the offline session arrived", str(s, "money"), "1000");
         check("its end reason", str(s, "endReason"), "Disconnected from the server");
         JsonObject t = summary();
         check("summary money counts it once", str(t, "money"), "21000");
         check("summary tokens", str(t, "tokens"), "110");
         check("summary sold", t.get("sold").getAsLong(), 7L);
         JsonObject overview = dash.get("/api/overview");
         check("overview: today's money", str(overview.getAsJsonObject("today"), "money"), "21000");
         check("overview: the last hour's money", str(overview.getAsJsonObject("lastHour"), "money"), "21000");
         check("overview: lifetime sold", overview.getAsJsonObject("lifetime").get("sold").getAsLong(), 7L);
      });

      step("4b. A crash with a session open", () -> {
         JsonObject before = summary();
         BigDecimal money = new BigDecimal(str(before, "money"));
         String sessionId = mod.tracker.startSession(System.currentTimeMillis());
         mod.read("1021000", "610");
         mod.read("1023000", "615");
         mod.tracker.sold(System.currentTimeMillis(), 3);
         yes("the session's start is acknowledged", eventually(EndToEnd::drained, 15_000L));
         check("the dashboard shows it open", str(session(sessionId), "status"), "open");
         // The game dies: the tracker's last save holds the open session; the link goes without a goodbye.
         mod.tracker.flush(System.currentTimeMillis());
         mod.link.close(2_000L);
         pause(500L);
         mod = new Mod(cloudDir);
         yes("the restarted link connects", eventually(EndToEnd::connected, 15_000L));
         yes("and sends the closed session", eventually(EndToEnd::drained, 15_000L));
         yes("the dashboard shows it ended", eventually(() -> "ended".equals(str(session(sessionId), "status")), 5_000L));
         JsonObject s = session(sessionId);
         check("with the crash reason", str(s, "endReason"), ProfitTracker.CRASH_REASON);
         check("and its money", str(s, "money"), "2000");
         check("summary money grew by the sale's sample", new BigDecimal(str(summary(), "money")).subtract(money), new BigDecimal("2000"));
         mod.link.publishState(mod.state(true, "play.pinkprison.net", "fishing", "Sakura Island"));
      });

      step("5. Commands", () -> {
         check("no command waits at the start", mod.link.pollCommand(), null);
         JsonObject pause = postCommand("pause", null);
         String pauseId = pause.get("id").getAsString();
         RemoteCommand got = awaitCommand(5_000L);
         yes("the mod receives the dashboard's pause", got != null);
         check("its id", got == null ? null : got.id(), pauseId);
         check("its type", got == null ? null : got.type(), "pause");
         check("its seq", got == null ? null : got.seq(), pause.get("seq").getAsLong());
         yes("the dashboard shows it received", eventually(() -> "received".equals(commandStatus(pauseId)), 5_000L));
         mod.link.commandExecuting(pauseId, "Pausing.");
         yes("then executing", eventually(() -> "executing".equals(commandStatus(pauseId)), 5_000L));
         mod.link.commandCompleted(pauseId, "Paused.");
         yes("then completed", eventually(() -> "completed".equals(commandStatus(pauseId)), 5_000L));
         check("with the mod's message", str(command(pauseId), "message"), "Paused.");

         JsonObject resume = postCommand("resume", null);
         String resumeId = resume.get("id").getAsString();
         RemoteCommand r = awaitCommand(5_000L);
         check("the mod receives resume", r == null ? null : r.id(), resumeId);
         mod.link.commandExecuting(resumeId, "Resuming.");
         mod.link.commandFailed(resumeId, "Nothing is paused, so there is nothing to resume.");
         yes("a failed command shows failed", eventually(() -> "failed".equals(commandStatus(resumeId)), 5_000L));
         check("with its message", str(command(resumeId), "message"), "Nothing is paused, so there is nothing to resume.");

         // The connection breaks while a command runs: the backend fails it and never sends it again.
         JsonObject sell = postCommand("sell", null);
         String sellId = sell.get("id").getAsString();
         RemoteCommand s = awaitCommand(5_000L);
         check("the mod receives sell", s == null ? null : s.id(), sellId);
         mod.link.commandExecuting(sellId, "Selling.");
         yes("sell is executing", eventually(() -> "executing".equals(commandStatus(sellId)), 5_000L));
         int before = relay.accepted;
         relay.cut();
         yes("the backend fails it when the connection is lost", eventually(() -> "failed".equals(commandStatus(sellId)), 10_000L));
         check("with the reason", str(command(sellId), "message"), "The connection to the mod was lost.");
         yes("the link reconnects", eventually(() -> connected() && relay.accepted > before, 15_000L));
         yes("no command is delivered again after the reconnect", holds(() -> mod.link.pollCommand() == null, 3_000L));
         mod.link.commandCompleted(sellId, "Sold 4 fish.");
         pause(500L);
         check("a late answer does not change the failed command", commandStatus(sellId), "failed");
         JsonObject stop = postCommand("stop", null);
         RemoteCommand st = awaitCommand(5_000L);
         check("the next command is the new one", st == null ? null : st.id(), stop.get("id").getAsString());
         mod.link.commandExecuting(st.id(), "Stopping.");
         mod.link.commandCompleted(st.id(), "Stopped.");
         yes("stop completed", eventually(() -> "completed".equals(commandStatus(st.id())), 5_000L));

         // A restart of the game: the highest accepted seq is kept, nothing old comes back.
         restart();
         yes("the restarted link connects", eventually(EndToEnd::connected, 15_000L));
         yes("no command is delivered after the restart", holds(() -> mod.link.pollCommand() == null, 2_000L));
         JsonObject start = postCommand("start", null);
         RemoteCommand sa = awaitCommand(5_000L);
         check("a new command after the restart is accepted", sa == null ? null : sa.id(), start.get("id").getAsString());
         mod.link.commandExecuting(start.get("id").getAsString(), "Starting.");
         mod.link.commandCompleted(start.get("id").getAsString(), "Started.");
         yes("and completes", eventually(() -> "completed".equals(commandStatus(start.get("id").getAsString())), 5_000L));
         Dash.Answer list = dash.send("GET", "/api/commands?status=completed", null);
         check("GET /api/commands?status=completed answers", list.status(), 200);
         check("and lists the three completed commands", list.json().get("total").getAsLong(), 3L);

         // set_auto_screenshots, carried out as CommandRunner and CloudBridge.Host do it.
         JsonObject autoArgs = new JsonObject();
         autoArgs.addProperty("enabled", false);
         autoArgs.addProperty("intervalSec", 1800);
         JsonObject auto = postCommand("set_auto_screenshots", autoArgs);
         RemoteCommand a = awaitCommand(5_000L);
         check("the mod receives set_auto_screenshots", a == null ? null : a.id(), auto.get("id").getAsString());
         check("with its arguments", a == null ? null : a.args().get("intervalSec").getAsInt() + " " + a.args().get("enabled").getAsBoolean(), "1800 false");
         JsonObject change = new JsonObject();
         change.addProperty("autoScreenshots", false);
         change.addProperty("screenshotIntervalSec", 1800);
         mod.link.applySettings(change);
         mod.link.commandCompleted(a.id(), "Automatic screenshots are off.");
         yes("it completes", eventually(() -> "completed".equals(commandStatus(a.id())), 5_000L));
         yes("the dashboard's settings follow", eventually(() -> {
            JsonObject settings = dash.get("/api/settings").getAsJsonObject("settings");
            return !settings.get("autoScreenshots").getAsBoolean() && settings.get("screenshotIntervalSec").getAsInt() == 1800;
         }, 5_000L));
         pause(1_000L);
         check("and the mod keeps them", mod.link.settings().autoScreenshots() + " " + mod.link.settings().screenshotIntervalSec(), "false 1800");

         JsonObject chatArgs = new JsonObject();
         chatArgs.addProperty("text", "hello from the e2e test");
         JsonObject chat = postCommand("chat", chatArgs);
         RemoteCommand ch = awaitCommand(5_000L);
         check("the mod receives the chat command", ch == null ? null : ch.id(), chat.get("id").getAsString());
         check("with its text", ch == null ? null : ch.text(), "hello from the e2e test");
         mod.link.commandExecuting(ch.id(), "Sending.");
         mod.link.commandCompleted(ch.id(), "Sent.");
         yes("and completes", eventually(() -> "completed".equals(commandStatus(ch.id())), 5_000L));
      });

      step("6. Screenshot upload", () -> {
         JsonObject shotCommand = postCommand("screenshot", null);
         String commandId = shotCommand.get("id").getAsString();
         RemoteCommand c = awaitCommand(5_000L);
         check("the mod receives screenshot", c == null ? null : c.id(), commandId);
         mod.link.commandExecuting(commandId, "Taking a screenshot.");
         int width = 160;
         int height = 90;
         int[] rgb = new int[width * height];
         for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
               rgb[y * width + x] = x < width / 2 ? 0xD02020 : 0x2040D0;
            }
         }
         JsonObject meta = new JsonObject();
         meta.addProperty("takenAt", System.currentTimeMillis());
         meta.addProperty("reason", "manual");
         meta.addProperty("commandId", commandId);
         meta.addProperty("status", "fishing");
         meta.addProperty("island", "Sakura Island");
         meta.addProperty("sessionSec", 42);
         meta.addProperty("money", "12500");
         meta.addProperty("tokens", "45");
         CloudLink.ScreenshotResult result = mod.link.uploadScreenshot(rgb, width, height, meta).get(60, TimeUnit.SECONDS);
         yes("the upload works: " + result.message(), result.ok());
         String id = result.id();
         mod.link.commandCompleted(commandId, "Screenshot uploaded (" + id + ").");
         yes("the screenshot command completes", eventually(() -> "completed".equals(commandStatus(commandId)), 5_000L));
         JsonObject listed = null;
         for (JsonObject item : items(dash.get("/api/screenshots?limit=50"))) {
            if (item.get("id").getAsString().equals(id)) {
               listed = item;
            }
         }
         yes("/api/screenshots lists it", listed != null);
         check("its size", listed == null ? null : listed.get("width").getAsInt() + "x" + listed.get("height").getAsInt(), "160x90");
         check("its reason", str(listed, "reason"), "manual");
         check("its command", str(listed, "commandId"), commandId);
         check("its island", str(listed, "island"), "Sakura Island");
         check("its money", str(listed, "money"), "12500");
         check("its type", str(listed, "contentType"), "image/jpeg");
         check("the latest screenshot", str(dash.get("/api/screenshots/latest").getAsJsonObject("screenshot"), "id"), id);
         Dash.Answer image = dash.send("GET", "/api/screenshots/" + id + "/image", null);
         check("the image is served", image.status(), 200);
         check("as JPEG", image.contentType(), "image/jpeg");
         byte[] bytes = image.body();
         yes("the bytes are a JPEG", bytes.length > 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF);
         BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(bytes));
         yes("and decode", decoded != null);
         check("to the right size", decoded == null ? null : decoded.getWidth() + "x" + decoded.getHeight(), "160x90");
         if (decoded != null) {
            int left = decoded.getRGB(20, 45);
            int right = decoded.getRGB(140, 45);
            yes("left half red", (left >> 16 & 0xFF) > 150 && (left & 0xFF) < 100);
            yes("right half blue", (right & 0xFF) > 150 && (right >> 16 & 0xFF) < 100);
         }

         // A full-HD frame of noise (a hard case for JPEG): scaled to 1280 wide and still accepted.
         int w = 1920;
         int h = 1080;
         int[] noise = new int[w * h];
         java.util.Random random = new java.util.Random(7);
         for (int i = 0; i < noise.length; i++) {
            noise[i] = random.nextInt(0x1000000);
         }
         JsonObject autoMeta = new JsonObject();
         autoMeta.addProperty("takenAt", System.currentTimeMillis());
         autoMeta.addProperty("reason", "auto");
         autoMeta.add("commandId", JsonNull.INSTANCE);
         autoMeta.addProperty("status", "fishing");
         autoMeta.add("island", JsonNull.INSTANCE);
         autoMeta.addProperty("sessionSec", 0);
         autoMeta.addProperty("money", "0");
         autoMeta.addProperty("tokens", "0");
         CloudLink.ScreenshotResult big = mod.link.uploadScreenshot(noise, w, h, autoMeta).get(90, TimeUnit.SECONDS);
         yes("a full-HD noise frame uploads: " + big.message(), big.ok());
         JsonObject info = dash.get("/api/screenshots/latest").getAsJsonObject("screenshot");
         check("as the latest", str(info, "id"), big.id());
         check("scaled to", info == null ? null : info.get("width").getAsInt() + "x" + info.get("height").getAsInt(), "1280x720");
         check("automatic", str(info, "reason"), "auto");
         System.out.println("  (that JPEG has " + (info == null ? "?" : info.get("sizeBytes").getAsLong()) + " bytes)");
      });

      step("7. Settings from the dashboard", () -> {
         mod.link.pollSettingsChange();
         int current = mod.link.settings().screenshotIntervalSec();
         int wanted = current == 600 ? 900 : 600;
         JsonObject body = new JsonObject();
         body.addProperty("screenshotIntervalSec", wanted);
         body.addProperty("earningsSource", "chat");
         body.addProperty("tokenRate", "1000.5");
         JsonObject answer = dash.call("PUT", "/api/settings", body, 200);
         check("the dashboard stored it", answer.getAsJsonObject("settings").get("screenshotIntervalSec").getAsInt(), wanted);
         CloudSettings[] seen = new CloudSettings[1];
         yes("the change reaches the mod", eventually(() -> {
            CloudSettings s = mod.link.pollSettingsChange();
            if (s != null) {
               seen[0] = s;
            }
            return seen[0] != null && seen[0].screenshotIntervalSec() == wanted;
         }, 5_000L));
         check("settings() has the interval", mod.link.settings().screenshotIntervalSec(), wanted);
         check("and the earnings source", mod.link.settings().earningsSource(), "chat");
         check("and the token rate", mod.link.settings().tokenRate().compareTo(new BigDecimal("1000.5")), 0);
         yes("the config file keeps it for offline use", eventually(() -> {
            try {
               return Files.readString(cloudDir.resolve(CloudConfig.FILE_NAME)).contains("\"screenshotIntervalSec\":" + wanted);
            } catch (IOException e) {
               return false;
            }
         }, 5_000L));
         check("nothing more changed", mod.link.pollSettingsChange(), null);
         JsonObject back = new JsonObject();
         back.addProperty("earningsSource", "scoreboard");
         dash.call("PUT", "/api/settings", back, 200);
         yes("changing it back reaches the mod too", eventually(() -> "scoreboard".equals(mod.link.settings().earningsSource()), 5_000L));
      });

      step("8. Revoking from the dashboard", () -> {
         dash.call("POST", "/api/devices/" + deviceId + "/revoke", new JsonObject(), 200);
         yes("the link reports revoked", eventually(() -> mod.state() == CloudLink.State.REVOKED, 10_000L));
         check("its status text", mod.link.status().text(System.currentTimeMillis()), "Access revoked");
         check("the token is forgotten", mod.config.paired(), false);
         check("the config says revoked", mod.config.revoked(), true);
         yes("the link stays down", holds(() -> mod.state() == CloudLink.State.REVOKED, 3_000L));
         check("no events are taken any more", mod.activity("error", "E2E revoked: not taken."), 0L);
         JsonObject device = dash.get("/api/devices").getAsJsonArray("devices").get(0).getAsJsonObject();
         yes("the dashboard shows it revoked", str(device, "revokedAt") != null);
         check("and offline", device.get("online").getAsBoolean(), false);
         CloudLink.ScreenshotResult upload = mod.link.uploadScreenshot(new int[] {0}, 1, 1, new JsonObject()).get(10, TimeUnit.SECONDS);
         yes("an upload is not even tried", !upload.ok());
         // The old token, straight to the backend.
         HttpClient http = HttpClient.newHttpClient();
         Throwable refused = null;
         try {
            http.newWebSocketBuilder()
               .header("Authorization", "Bearer " + token[0])
               .buildAsync(URI.create(backend.replaceFirst("^http", "ws") + "/ws/device"), new WebSocket.Listener() {
               })
               .get(10, TimeUnit.SECONDS)
               .abort();
         } catch (ExecutionException | CompletionException e) {
            refused = e.getCause();
         }
         yes("a reconnect with the old token is refused", refused instanceof WebSocketHandshakeException);
         check("with HTTP 401", refused instanceof WebSocketHandshakeException h ? h.getResponse().statusCode() : null, 401);
         HttpResponse<String> shot = http.send(HttpRequest.newBuilder(URI.create(backend + "/api/device/screenshots"))
            .header("Authorization", "Bearer " + token[0])
            .header("Content-Type", "image/jpeg")
            .header("X-Screenshot-Id", java.util.UUID.randomUUID().toString())
            .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, 0}))
            .build(), HttpResponse.BodyHandlers.ofString());
         check("an upload with the old token gets 401", shot.statusCode(), 401);
         mod.close();
         Mod again = new Mod(cloudDir);
         mod = again;
         pause(1_500L);
         check("after a restart it stays revoked", mod.state(), CloudLink.State.REVOKED);
      });

      step("9. Pairing again, an idle connection, unpairing from the mod", () -> {
         String code = dash.call("POST", "/api/devices/pairing-codes", new JsonObject(), 200).get("code").getAsString();
         CloudLink.Result paired = mod.link.pair(code, "E2E PC 2").get(20, TimeUnit.SECONDS);
         yes("a revoked mod can be paired again: " + paired.message(), paired.ok());
         String second = mod.config.deviceId();
         yes("as a new device", second != null && !second.equals(deviceId));
         yes("it connects", eventually(EndToEnd::connected, 15_000L));
         check("the replay counter started again", mod.config.commandSeq(), 0L);
         JsonObject pause = postCommand("pause", null);
         RemoteCommand p = awaitCommand(5_000L);
         check("the new device's first command (seq " + pause.get("seq").getAsLong() + ") is accepted", p == null ? null : p.id(), pause.get("id").getAsString());
         mod.link.commandCompleted(p.id(), "Paused.");
         yes("and completes", eventually(() -> "completed".equals(commandStatus(p.id())), 5_000L));
         // No state snapshot on this link: only the heartbeat keeps the socket alive.
         int accepted = relay.accepted;
         long since = mod.link.status().since();
         yes("the idle connection stays up for 40 s", holds(EndToEnd::connected, 40_000L));
         check("without reconnecting", relay.accepted == accepted && mod.link.status().since() == since, true);
         mod.activity("mod_started", "E2E second: after the idle time.");
         yes("and still delivers", eventually(() -> drained() && activityLines("E2E second:").size() == 1, 10_000L));
         CloudLink.Result unpaired = mod.link.unpair().get(20, TimeUnit.SECONDS);
         check("unpairing from the mod", unpaired.message(), "Unpaired.");
         check("it is not paired any more", mod.config.paired(), false);
         check("and not revoked (the owner chose it)", mod.config.revoked(), false);
         yes("its status says so", eventually(() -> mod.state() == CloudLink.State.NOT_PAIRED, 5_000L));
         yes("the dashboard shows the device revoked", eventually(() -> {
            for (JsonElement element : dash.get("/api/devices").getAsJsonArray("devices")) {
               JsonObject device = element.getAsJsonObject();
               if (second.equals(str(device, "id"))) {
                  return str(device, "revokedAt") != null && !device.get("online").getAsBoolean();
               }
            }
            return false;
         }, 5_000L));
      });

      step("Secrets", () -> {
         boolean leaked = false;
         synchronized (LOG) {
            for (String line : LOG) {
               leaked |= token[0] != null && line.contains(token[0]);
            }
         }
         yes("the token is in no log line of the link", !leaked && token[0] != null);
         yes("nor in the link's or the config's text", !mod.link.toString().contains(String.valueOf(token[0])) && !mod.config.toString().contains(String.valueOf(token[0])));
      });

      mod.close();
      System.out.println();
      if (fails == 0) {
         System.out.println("ALL PASSED (" + checks + " checks)");
         System.exit(0);
      }
      System.out.println(fails + " of " + checks + " checks FAILED");
      System.exit(1);
   }
}
