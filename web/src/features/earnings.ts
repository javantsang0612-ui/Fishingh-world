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

/**
 * How many ms of each bucket lie inside [from, to). The backend's grid includes the bucket that
 * holds `from` and the running one that holds `to`, and their sums only cover that part. A bucket
 * ends where the next one starts (so a day with a clock change keeps its real length); the last
 * one after its nominal length.
 */
export function bucketCoverage(points: ReadonlyArray<{ t: number }>, from: number, to: number, bucketMs: number): number[] {
  return points.map((p, i) => {
    const end = points[i + 1]?.t ?? p.t + bucketMs;
    return Math.max(0, Math.min(end, to) - Math.max(p.t, from));
  });
}

/**
 * Money, tokens and fish per hour for each bucket, over the part of it inside the range. Buckets
 * with less than a tenth of their length (at most 5 minutes) inside are left out: a few seconds
 * of data would otherwise stand for a whole hour.
 */
export function ratePoints(points: SeriesPoint[], from: number, to: number, bucketMs: number): TimePoint[] {
  const coverage = bucketCoverage(points, from, to, bucketMs);
  const least = Math.min(bucketMs / 10, 300_000);
  const out: TimePoint[] = [];
  points.forEach((p, i) => {
    const covered = coverage[i]!;
    if (covered <= 0 || covered < least) return;
    const factor = 3_600_000 / covered;
    out.push({ t: p.t, money: toNumber(p.money) * factor, tokens: toNumber(p.tokens) * factor, fish: p.fish * factor });
  });
  return out;
}
