package io.github.worldautofish.cloud;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The queue of events the backend has not acknowledged yet (PROTOCOL.md, section 2.1), kept in a
 * file so it survives a restart or a crash.
 *
 * <p>Every event gets the next {@code seq} and the id {@code <installId>:<seq>}. The numbering
 * never starts again for one {@code installId}: it is written into the file and carried on after
 * a restart, also when the queue is empty. Should the file be lost or unreadable, a new
 * {@code installId} is made, so an id is never used twice.
 *
 * <p>The queue is bounded (5,000 events, 4 MB). When it is full the oldest chat events go first,
 * then the oldest activity events, and only then the oldest of the rest (samples and sessions).
 *
 * <p>Thread-safe. {@link #add}, {@link #ack}, {@link #drop}, {@link #clear}, {@link #peek} and the
 * getters work in memory and are quick: any thread, the game thread included. {@link #open} and
 * {@link #flush} touch the disk: open once while the mod starts, and leave flushing to
 * {@link CloudLink}'s own thread. Only events that reached the disk are handed out by
 * {@link #peek}, so an event the backend has seen is never forgotten by a crash.
 *
 * <p>The file is a list of lines: a header, then one line per event, acknowledgement or drop. A
 * crash can at worst tear the last line; such a line is ignored when the file is read.
 */
public final class EventBuffer {
   public static final String FILE_NAME = "world-autofish-events.jsonl";
   /** The protocol's bounds. */
   public static final int MAX_EVENTS = 5000;
   public static final long MAX_BYTES = 4L * 1024 * 1024;
   /** At most this many events in one frame. */
   public static final int MAX_FRAME_EVENTS = 100;
   /** One frame's events are kept under this many bytes, and one event under {@link #MAX_EVENT_BYTES}. */
   public static final int MAX_FRAME_BYTES = 256 * 1024;
   public static final int MAX_EVENT_BYTES = 16 * 1024;
   private static final long MAX_FILE_BYTES = 64L * 1024 * 1024;
   private static final int FORMAT = 1;

   /**
    * One buffered event as it goes over the wire.
    *
    * @param id {@code <installId>:<seq>}
    * @param seq its number in this installation's stream
    * @param ts when it happened (ms since the epoch)
    * @param type "sample", "session", "activity", "chat"
    * @param json the whole event as JSON text: {@code {"id","seq","ts","type","data"}}
    */
   public record Event(String id, long seq, long ts, String type, String json) {
   }

   private static final class Entry {
      final Event event;
      final int bytes;
      final String dataJson;
      boolean onDisk;

      Entry(Event event, String dataJson, int bytes) {
         this.event = event;
         this.dataJson = dataJson;
         this.bytes = bytes;
      }
   }

   private final Path file;
   private final int maxEvents;
   private final long maxBytes;
   private final Object diskLock = new Object();
   private final TreeMap<Long, Entry> entries = new TreeMap<>();
   private final TreeSet<Long> chat = new TreeSet<>();
   private final TreeSet<Long> activity = new TreeSet<>();
   private final TreeSet<Long> other = new TreeSet<>();
   /** Lines not written to the file yet, and the entries among them. */
   private List<String> pendingLines = new ArrayList<>();
   private List<Entry> pendingEntries = new ArrayList<>();
   private String installId;
   private long nextSeq = 1L;
   private long totalBytes;
   private long dropped;
   /** Lines in the file beyond the header; when most of them are dead the file is written afresh. */
   private int fileLines;
   private boolean rewrite;
   private boolean writeFailed;

   private EventBuffer(Path file, int maxEvents, long maxBytes) {
      this.file = file;
      this.maxEvents = Math.max(1, maxEvents);
      this.maxBytes = Math.max(1024L, maxBytes);
   }

   /** Opens the buffer with the protocol's bounds. See {@link #open(Path, int, long)}. */
   public static EventBuffer open(Path file) {
      return open(file, MAX_EVENTS, MAX_BYTES);
   }

   /**
    * Reads the buffer's file, or starts an empty buffer with a new installId when there is none.
    * A torn or unreadable line is skipped. A file whose header cannot be read is moved aside as
    * {@code <name>.damaged-<time>} and a fresh buffer with a new installId starts. Never throws.
    * Touches the disk: call it once at startup.
    */
   public static EventBuffer open(Path file, int maxEvents, long maxBytes) {
      EventBuffer buffer = new EventBuffer(file, maxEvents, maxBytes);
      boolean readable = false;
      try {
         if (Files.exists(file)) {
            if (Files.size(file) > MAX_FILE_BYTES) {
               throw new IOException("the file is too large");
            }
            readable = buffer.read(Files.readAllBytes(file));
            if (!readable) {
               throw new IOException("the header line is missing");
            }
         }
      } catch (Exception e) {
         Path aside = AtomicFiles.setAside(file, System.currentTimeMillis());
         CloudLog.warn("The event buffer file could not be read (" + CloudLog.describe(e) + "). Starting an empty one"
            + (aside == null ? "." : "; the old file is kept as " + aside.getFileName() + "."));
         buffer = new EventBuffer(file, maxEvents, maxBytes);
      }
      if (buffer.installId == null) {
         buffer.installId = UUID.randomUUID().toString();
      }
      // Start from a clean file: header, then the live events. This also drops a torn last line.
      buffer.rewrite = true;
      buffer.flush();
      return buffer;
   }

   /** Fills the buffer from the file's bytes. False when the header is missing or wrong. */
   private boolean read(byte[] bytes) {
      String text = new String(bytes, StandardCharsets.UTF_8);
      String[] lines = text.split("\n", -1);
      JsonObject header = Json.object(lines[0].trim());
      String id = Json.string(header, "installId");
      if (header == null || !"m".equals(Json.string(header, "k")) || !CloudConfig.isUuid(id)) {
         return false;
      }
      this.installId = id;
      long highest = Math.max(0L, Json.number(header, "next", 1L) - 1L);
      int unreadable = 0;
      for (int i = 1; i < lines.length; i++) {
         String line = lines[i].trim();
         if (line.isEmpty()) {
            continue;
         }
         JsonObject json = Json.object(line);
         String kind = Json.string(json, "k");
         long seq = Json.number(json, "seq", 0L);
         if (json == null || kind == null || seq <= 0L) {
            unreadable++;
            continue;
         }
         highest = Math.max(highest, seq);
         switch (kind) {
            case "e" -> {
               String type = Json.string(json, "type");
               JsonObject data = Json.child(json, "data");
               if (type == null || data == null || this.entries.containsKey(seq)) {
                  unreadable++;
                  continue;
               }
               Entry entry = this.entry(seq, Json.number(json, "ts", 0L), type, Json.text(data));
               entry.onDisk = true;
               this.insert(entry);
            }
            case "a" -> this.removeUpTo(seq);
            case "d" -> this.remove(seq);
            default -> unreadable++;
         }
      }
      // A line that could not be read may have been an event: leave its number unused.
      this.nextSeq = highest + 1L + unreadable;
      this.enforceBounds();
      this.pendingLines.clear();
      this.pendingEntries.clear();
      return true;
   }

   /** The id of this installation's event stream; part of every event id. */
   public synchronized String installId() {
      return this.installId;
   }

   /** The number the next event will get. */
   public synchronized long nextSeq() {
      return this.nextSeq;
   }

   /** How many events wait for an acknowledgement. */
   public synchronized int size() {
      return this.entries.size();
   }

   /** The size of the waiting events, in bytes of their JSON. */
   public synchronized long bytes() {
      return this.totalBytes;
   }

   /** How many events were dropped because the buffer was full, since it was opened. */
   public synchronized long dropped() {
      return this.dropped;
   }

   /**
    * Adds an event and returns its seq. Returns 0, and stores nothing, when the event cannot be
    * taken: no type, data that is not valid JSON (NaN), or an event larger than
    * {@link #MAX_EVENT_BYTES}. Works in memory only; the event reaches the disk at the next
    * {@link #flush}. The data object is copied into text here, so the caller may reuse it.
    */
   public long add(String type, long ts, JsonObject data) {
      if (type == null || type.isBlank()) {
         return 0L;
      }
      String dataJson;
      try {
         dataJson = data == null ? "{}" : Json.text(data);
      } catch (RuntimeException e) {
         return 0L;
      }
      synchronized (this) {
         Entry entry = this.entry(this.nextSeq, ts, type, dataJson);
         if (entry.bytes > MAX_EVENT_BYTES) {
            return 0L;
         }
         this.nextSeq++;
         this.insert(entry);
         this.pendingLines.add(line(entry));
         this.pendingEntries.add(entry);
         this.enforceBounds();
         return entry.event.seq;
      }
   }

   /**
    * The oldest events that are safely on disk, oldest first: at most {@code maxEvents} of them and
    * at most {@code maxBytes} of JSON (but always one, if there is one).
    */
   public synchronized List<Event> peek(int maxEvents, int maxBytes) {
      List<Event> out = new ArrayList<>();
      long bytes = 0L;
      for (Entry entry : this.entries.values()) {
         if (!entry.onDisk || out.size() >= maxEvents || !out.isEmpty() && bytes + entry.bytes > maxBytes) {
            break;
         }
         out.add(entry.event);
         bytes += entry.bytes;
      }
      return out;
   }

   /** The backend stored everything up to this seq: those events leave the buffer. Returns how many left. */
   public synchronized int ack(long seq) {
      int removed = this.removeUpTo(seq);
      if (removed > 0) {
         this.pendingLines.add("{\"k\":\"a\",\"seq\":" + seq + "}");
      }
      return removed;
   }

   /** Removes one event (one the backend will not take). Returns false when it was not there. */
   public synchronized boolean drop(long seq) {
      if (!this.remove(seq)) {
         return false;
      }
      this.pendingLines.add("{\"k\":\"d\",\"seq\":" + seq + "}");
      return true;
   }

   /** Empties the buffer (the device was unpaired). The numbering carries on. */
   public synchronized void clear() {
      if (this.entries.isEmpty()) {
         return;
      }
      this.removeUpTo(this.nextSeq);
      this.rewrite = true;
   }

   /** Whether {@link #flush} has something to write. */
   public synchronized boolean needsFlush() {
      return this.rewrite || !this.pendingLines.isEmpty();
   }

   /**
    * Writes what changed since the last flush to the file and forces it to the disk. Touches the
    * disk: not for the game thread. Never throws; after a failed write the next flush writes the
    * whole file again, and the events stay in memory meanwhile.
    */
   public void flush() {
      synchronized (this.diskLock) {
         List<String> lines;
         List<Entry> written;
         boolean whole;
         String header;
         synchronized (this) {
            if (!this.rewrite && this.pendingLines.isEmpty()) {
               return;
            }
            whole = this.rewrite || this.fileLines + this.pendingLines.size() > 2 * this.entries.size() + 500;
            header = "{\"k\":\"m\",\"v\":" + FORMAT + ",\"installId\":\"" + this.installId + "\",\"next\":" + this.nextSeq + "}";
            if (whole) {
               lines = new ArrayList<>(this.entries.size());
               written = new ArrayList<>(this.entries.values());
               for (Entry entry : written) {
                  lines.add(line(entry));
               }
            } else {
               lines = this.pendingLines;
               written = this.pendingEntries;
            }
            this.pendingLines = new ArrayList<>();
            this.pendingEntries = new ArrayList<>();
            this.rewrite = false;
         }
         boolean ok = true;
         try {
            if (whole) {
               StringBuilder text = new StringBuilder(header).append('\n');
               for (String line : lines) {
                  text.append(line).append('\n');
               }
               AtomicFiles.write(this.file, text.toString().getBytes(StandardCharsets.UTF_8), true);
            } else {
               StringBuilder text = new StringBuilder();
               for (String line : lines) {
                  text.append(line).append('\n');
               }
               try (FileChannel channel = FileChannel.open(this.file, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                  ByteBuffer buffer = ByteBuffer.wrap(text.toString().getBytes(StandardCharsets.UTF_8));
                  while (buffer.hasRemaining()) {
                     channel.write(buffer);
                  }
                  channel.force(false);
               }
            }
         } catch (Exception e) {
            ok = false;
            if (!this.writeFailed) {
               CloudLog.warn("The event buffer file could not be written: " + CloudLog.describe(e) + ". Events are kept in memory.");
            }
         }
         synchronized (this) {
            this.writeFailed = !ok;
            if (ok) {
               this.fileLines = whole ? lines.size() : this.fileLines + lines.size();
            } else {
               this.rewrite = true;
            }
            // Also after a failed write: a disk that is full must not stop the events from being sent.
            for (Entry entry : written) {
               entry.onDisk = true;
            }
         }
      }
   }

   // ---------------------------------------------------------------- Inside (callers hold the lock)

   private Entry entry(long seq, long ts, String type, String dataJson) {
      String id = this.installId + ":" + seq;
      JsonObject head = new JsonObject();
      head.addProperty("id", id);
      head.addProperty("seq", seq);
      head.addProperty("ts", ts);
      head.addProperty("type", type);
      String headJson = Json.text(head);
      String json = headJson.substring(0, headJson.length() - 1) + ",\"data\":" + dataJson + "}";
      return new Entry(new Event(id, seq, ts, type, json), dataJson, json.getBytes(StandardCharsets.UTF_8).length);
   }

   private static String line(Entry entry) {
      JsonObject head = new JsonObject();
      head.addProperty("k", "e");
      head.addProperty("seq", entry.event.seq);
      head.addProperty("ts", entry.event.ts);
      head.addProperty("type", entry.event.type);
      String headJson = Json.text(head);
      return headJson.substring(0, headJson.length() - 1) + ",\"data\":" + entry.dataJson + "}";
   }

   private TreeSet<Long> group(String type) {
      return "chat".equals(type) ? this.chat : "activity".equals(type) ? this.activity : this.other;
   }

   private void insert(Entry entry) {
      this.entries.put(entry.event.seq, entry);
      this.group(entry.event.type).add(entry.event.seq);
      this.totalBytes += entry.bytes;
   }

   private boolean remove(long seq) {
      Entry entry = this.entries.remove(seq);
      if (entry == null) {
         return false;
      }
      this.group(entry.event.type).remove(seq);
      this.totalBytes -= entry.bytes;
      return true;
   }

   private int removeUpTo(long seq) {
      int removed = 0;
      while (!this.entries.isEmpty() && this.entries.firstKey() <= seq) {
         this.remove(this.entries.firstKey());
         removed++;
      }
      return removed;
   }

   /** Drops events until the buffer fits again: the oldest chat, then the oldest activity, then the oldest of the rest. */
   private void enforceBounds() {
      while (this.entries.size() > this.maxEvents || this.totalBytes > this.maxBytes) {
         TreeSet<Long> from = !this.chat.isEmpty() ? this.chat : !this.activity.isEmpty() ? this.activity : this.other;
         if (from.isEmpty()) {
            return;
         }
         long seq = from.first();
         this.remove(seq);
         this.pendingLines.add("{\"k\":\"d\",\"seq\":" + seq + "}");
         this.dropped++;
      }
   }
}
