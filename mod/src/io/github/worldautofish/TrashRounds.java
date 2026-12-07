package io.github.worldautofish;

/**
 * One /trash round. Server lag can drop a shift-click into the /trash menu, so after each try the
 * inventory is checked again, and /trash is done again until no junk is left. There is no set
 * number of tries: while tries keep getting junk out it simply carries on. Only a try that gets
 * nothing out at all makes it wait before the next (longer each time, so a very laggy server gets
 * time to catch up), and only after {@link #STUCK_TRIES} such tries in a row (about 45 seconds of
 * nothing moving) does it go back to fishing and leave the rest for later.
 * Plain Java, so it can be checked offline.
 */
final class TrashRounds {
   /** Tries in a row that got no junk out at all before it leaves the rest for later. */
   static final int STUCK_TRIES = 8;
   /** After closing the /trash menu, wait this long (ticks) for the server to answer before looking at the inventory. */
   static final int CHECK_AFTER_TICKS = 30;
   /** Longest wait (ticks) before another try after tries that got nothing out. */
   static final int MAX_WAIT_TICKS = 200;

   private int tries;
   private int junkAtStart;
   private int lastLeft;
   private int stuck;

   /** A new round, with this much junk in the inventory. */
   void start(int junk) {
      this.tries = 0;
      this.junkAtStart = junk;
      this.lastLeft = junk;
      this.stuck = 0;
   }

   /** One try is over (the menu closed, or never opened). */
   void tried() {
      this.tries++;
   }

   int tries() {
      return this.tries;
   }

   /** Whether to do /trash again, with this much junk still in the inventory after the last try. */
   boolean again(int junkLeft) {
      if (junkLeft <= 0) {
         return false;
      }
      if (junkLeft < this.lastLeft) {
         this.stuck = 0;
      } else {
         this.stuck++;
      }
      this.lastLeft = junkLeft;
      return this.stuck < STUCK_TRIES;
   }

   /** Ticks to wait before the next try: none to speak of after a try that got junk out, longer after each that did not. */
   int waitTicks() {
      return this.stuck == 0 ? 0 : Math.min(MAX_WAIT_TICKS, 20 << Math.min(4, this.stuck - 1));
   }

   /** Junk items gone this round. */
   int gone(int junkLeft) {
      return Math.max(0, this.junkAtStart - junkLeft);
   }
}
