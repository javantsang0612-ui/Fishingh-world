package io.github.worldautofish;

/**
 * What the online integration may read from and ask of the autofishing routine
 * (AutoFishClient). Every action goes through the routine's own functions; nothing here fishes,
 * walks or sells by itself. Client thread only.
 */
interface ModControl {
   /** In a world, with a player. */
   boolean inWorld();

   /** The routine's phase name: "OFF", "FISH", "TO_VENDOR", ... */
   String phase();

   /** Autofishing was switched on and not switched off since (it may be waiting to start again). */
   boolean sessionOn();

   /** Off and about to start again by itself. */
   boolean retrying();

   /** On a selling trip, including the walk back. */
   boolean selling();

   /** What it is doing, in plain words. */
   String doing();

   /** The island's name from its sign, or null when unknown. */
   String island();

   /** On the void island, fished from inside the water. */
   boolean voidIsland();

   /** Empty slots in the main inventory and hotbar (of 36). */
   int freeSlots();

   /** Fish in the inventory. */
   int fishCount();

   /** Like the control page's Start (closes the pause menu, picks the rod, then F8). Takes effect in the next tick. */
   void start();

   /** Forgets a Start or Sell asked for with {@link #start} or {@link #sell} that has not taken effect yet. */
   void cancelQueued();

   /** Switches off whatever runs (autofishing or coal mining), for good, with this message. */
   void stopAll(String text);

   /** Stops, then starts over from the island's landing with /fishing, as after a problem. */
   void restart();

   /** Like the F9 key. Takes effect in the next tick. */
   void sell();

   /** Cancels the selling trip under way and walks back to the fishing spot. Null when that began, else why it cannot. */
   String returnToSpot();
}
