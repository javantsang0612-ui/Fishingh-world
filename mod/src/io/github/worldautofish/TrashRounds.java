package io.github.worldautofish;

/**
 * Counts the tries of one /trash round. Server lag can drop a shift-click into the /trash menu,
 * so after each try the inventory is checked again, and /trash is done again while junk is left,
 * up to {@link #MAX_TRIES} tries in all. Plain Java, so it can be checked offline.
 */
final class TrashRounds {
   /** Most /trash tries in one round. */
   static final int MAX_TRIES = 4;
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

   /** Whether to do /trash again, with this much junk still in the inventory after the last try. */
   boolean again(int junkLeft) {
      return junkLeft > 0 && this.tries < MAX_TRIES;
   }

   /** Junk items gone this round. */
   int gone(int junkLeft) {
      return Math.max(0, this.junkAtStart - junkLeft);
   }
}
