package io.github.worldautofish;

/**
 * One /trash round: /trash is always done {@link #TRIES} times in a row, so junk that a laggy
 * server put back after the first try goes in on the second. Plain Java, so it can be checked offline.
 */
final class TrashRounds {
   /** /trash tries in every round. */
   static final int TRIES = 2;
   /** After closing the /trash menu, wait this long (ticks) for the server to answer before looking at the inventory. */
   static final int CHECK_AFTER_TICKS = 30;

   private int tries;
   private int junkAtStart;

   /** A new round, with this much junk in the inventory. */
   void start(int junk) {
      this.tries = 0;
      this.junkAtStart = junk;
   }

   /** One try is over (the menu closed, or never opened). */
   void tried() {
      this.tries++;
   }

   int tries() {
      return this.tries;
   }

   /** Whether to do /trash again: until it has been done twice. */
   boolean again() {
      return this.tries < TRIES;
   }

   /** Junk items gone this round. */
   int gone(int junkLeft) {
      return Math.max(0, this.junkAtStart - junkLeft);
   }
}
