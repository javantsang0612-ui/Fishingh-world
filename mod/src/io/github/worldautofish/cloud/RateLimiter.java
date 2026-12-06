package io.github.worldautofish.cloud;

/**
 * A token bucket: so many actions per second on average, with a small burst. Used for chat
 * messages and server commands sent on behalf of the dashboard (1 per second, burst of 3).
 * Thread-safe; any thread. The caller passes the time, in milliseconds of any steady clock.
 */
public final class RateLimiter {
   private final double perMilli;
   private final double burst;
   private double available;
   private long lastAt;
   private boolean used;

   /** A limiter that allows {@code perSecond} actions a second, and {@code burst} at once after a quiet spell. */
   public RateLimiter(double perSecond, int burst) {
      if (!(perSecond > 0.0) || burst < 1) {
         throw new IllegalArgumentException("rate and burst must be positive");
      }
      this.perMilli = perSecond / 1000.0;
      this.burst = burst;
      this.available = burst;
   }

   /** The limiter for chat and commands: 1 per second, burst of 3. */
   public static RateLimiter forChat() {
      return new RateLimiter(1.0, 3);
   }

   /** Takes one action's worth if there is one. False: too many, try later. A clock that runs backwards gains nothing. */
   public synchronized boolean tryAcquire(long nowMillis) {
      if (this.used && nowMillis > this.lastAt) {
         this.available = Math.min(this.burst, this.available + (nowMillis - this.lastAt) * this.perMilli);
      }
      if (!this.used || nowMillis > this.lastAt) {
         this.lastAt = nowMillis;
      }
      this.used = true;
      if (this.available >= 1.0) {
         this.available -= 1.0;
         return true;
      }
      return false;
   }
}
