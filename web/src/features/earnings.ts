import type { SeriesPoint } from "@shared/api-types.ts";
import { mulDecimal, toNumber } from "../lib/decimal.ts";
import type { TimePoint } from "../charts/TimeChart.tsx";

/** Series points as plot points: per bucket, or running totals from the start of the range. */
export function plotEarnings(points: SeriesPoint[], rate: string, cumulative: boolean): TimePoint[] {
  let money = 0;
  let tokens = 0;
  let combined = 0;
  return points.map((p) => {
    const m = toNumber(p.money);
    const t = toNumber(p.tokens);
    const c = m + toNumber(mulDecimal(p.tokens, rate));
    if (cumulative) {
      money += m;
      tokens += t;
      combined += c;
      return { t: p.t, money, tokens, combined };
    }
    return { t: p.t, money: m, tokens: t, combined: c };
  });
}

/** Whether a token value has been set, so a combined figure means something. */
export function hasRate(rate: string | null | undefined): boolean {
  return !!rate && toNumber(rate) > 0;
}
