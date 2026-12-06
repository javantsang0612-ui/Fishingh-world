package io.github.worldautofish;

import java.math.BigDecimal;

/**
 * Earnings read from chat, for the "chat" earnings source. One sale can show up both as a
 * "Sold 24 fish for $489.55B + 15.46K tokens." line and as "+$489.55B" / "+15.46K TOKENS" lines;
 * whichever comes first is counted and its twin within a few seconds is not. No game classes;
 * one thread (the client thread).
 */
final class ChatEarnings {
   /** A twin line arrives within this long of the first. */
   static final long TWIN_MS = 5_000L;
   private static final long NEVER = Long.MIN_VALUE / 2;

   /** What to add to the tracker: either may be null. */
   record Gain(BigDecimal money, BigDecimal tokens) {
   }

   private long soldAt = NEVER;
   private boolean soldMoneyUnmatched;
   private boolean soldTokensUnmatched;
   private long moneyLineAt = NEVER;
   private boolean moneyLineUnmatched;
   private long tokenLineAt = NEVER;
   private boolean tokenLineUnmatched;

   /** A "Sold n fish for ..." line. */
   Gain sold(long now, BigDecimal money, BigDecimal tokens) {
      BigDecimal m = money;
      BigDecimal t = tokens;
      if (m != null && this.moneyLineUnmatched && recent(now, this.moneyLineAt)) {
         this.moneyLineUnmatched = false;
         m = null;
      }
      if (t != null && this.tokenLineUnmatched && recent(now, this.tokenLineAt)) {
         this.tokenLineUnmatched = false;
         t = null;
      }
      this.soldAt = now;
      this.soldMoneyUnmatched = m != null;
      this.soldTokensUnmatched = t != null;
      return new Gain(m, t);
   }

   /** A "+$..." line. Null when it is the twin of a sale line just counted. */
   BigDecimal money(long now, BigDecimal amount) {
      if (this.soldMoneyUnmatched && recent(now, this.soldAt)) {
         this.soldMoneyUnmatched = false;
         return null;
      }
      this.moneyLineAt = now;
      this.moneyLineUnmatched = true;
      return amount;
   }

   /** A "+... TOKENS" line. Null when it is the twin of a sale line just counted. */
   BigDecimal tokens(long now, BigDecimal amount) {
      if (this.soldTokensUnmatched && recent(now, this.soldAt)) {
         this.soldTokensUnmatched = false;
         return null;
      }
      this.tokenLineAt = now;
      this.tokenLineUnmatched = true;
      return amount;
   }

   private static boolean recent(long now, long at) {
      return now >= at && now - at <= TWIN_MS;
   }
}
