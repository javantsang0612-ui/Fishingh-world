package io.github.worldautofish;

/**
 * When the next automatic screenshot is due: every interval while in a world, counted from the
 * last screenshot or from joining, whichever is later. No game classes; one thread.
 */
final class ScreenshotSchedule {
   private long inWorldSince;
   private long lastAt;
   /** After a failed automatic screenshot: the next try, 0 for none. */
   private long retryAt;

   /** Called every second or so with whether the game is in a world. */
   void world(long now, boolean inWorld) {
      if (!inWorld) {
         this.inWorldSince = 0L;
      } else if (this.inWorldSince == 0L) {
         this.inWorldSince = now;
      }
   }

   /** Whether an automatic screenshot is due now. */
   boolean due(long now, boolean auto, int intervalSec) {
      if (!auto || this.inWorldSince == 0L || intervalSec <= 0) {
         return false;
      }
      if (this.retryAt != 0L) {
         return now >= this.retryAt;
      }
      long from = Math.max(this.inWorldSince, this.lastAt);
      return now - from >= intervalSec * 1000L;
   }

   /** A screenshot was taken (automatic or asked for): the next automatic one counts from here. */
   void taken(long now) {
      this.lastAt = now;
      this.retryAt = 0L;
   }

   /** An automatic screenshot failed: try again in a minute (or at the interval, if that is shorter). */
   void retrySoon(long now, int intervalSec) {
      this.retryAt = now + Math.min(60_000L, Math.max(1, intervalSec) * 1000L);
   }

   /** When the last screenshot was taken (ms since the epoch), 0 for never. */
   long lastAt() {
      return this.lastAt;
   }
}
