import { describe, expect, it } from "vitest";
import type { SeriesPoint } from "@shared/api-types.ts";
import { bucketCoverage, ratePoints } from "./earnings.ts";

const MIN = 60_000;
const HOUR = 3_600_000;

function point(t: number, money: string, fish = 0): SeriesPoint {
  return { t, money, tokens: "0", fish, sold: 0, fishingSec: 0, activeSec: 0, idleSec: 0, sales: 0, samples: 1 } as SeriesPoint;
}

describe("per-hour bars", () => {
  it("measures how much of the first and the running bucket is inside the range", () => {
    // 15-minute buckets; range 10:02 .. 10:32 (as minutes from midnight).
    const points = [point(600 * MIN, "0"), point(615 * MIN, "0"), point(630 * MIN, "0")];
    expect(bucketCoverage(points, 602 * MIN, 632 * MIN, 15 * MIN)).toEqual([13 * MIN, 15 * MIN, 2 * MIN]);
  });
  it("uses the next point's start as a bucket's end (days with a clock change)", () => {
    const points = [point(0, "0"), point(25 * HOUR, "0")];
    expect(bucketCoverage(points, 0, 30 * HOUR, 24 * HOUR)).toEqual([25 * HOUR, 5 * HOUR]);
  });
  it("scales each bucket by its covered part, so the running bar is not understated", () => {
    // 2 minutes into the running 15-minute bucket, 200 earned: 6,000 per hour, not 800.
    const points = [point(600 * MIN, "1500"), point(615 * MIN, "200")];
    const rates = ratePoints(points, 600 * MIN, 617 * MIN, 15 * MIN);
    expect(rates.map((r) => r.money)).toEqual([6000, 6000]);
    // A day bucket 1 hour old with 1,000 earned: 1,000 per hour.
    expect(ratePoints([point(0, "1000", 30)], 0, HOUR, 24 * HOUR)).toEqual([{ t: 0, money: 1000, tokens: 0, fish: 30 }]);
  });
  it("leaves out buckets with only a few seconds inside the range", () => {
    const points = [point(0, "5"), point(15 * MIN, "10"), point(30 * MIN, "1")];
    const rates = ratePoints(points, 14 * MIN + 30_000, 30 * MIN + 5000, 15 * MIN);
    expect(rates.map((r) => r.t)).toEqual([15 * MIN]);
  });
});
