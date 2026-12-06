import { describe, expect, it } from "vitest";
import { addDecimal, combinedValue, mulDecimal, parseDecimal, perHour, toDecimalString } from "./decimal.ts";
import { formatAmount, formatDuration, formatExact, formatMoney, timeAgo } from "./format.ts";

describe("decimal strings", () => {
  it("round-trips", () => {
    expect(toDecimalString(parseDecimal("489550000000.5")!)).toBe("489550000000.5");
    expect(toDecimalString(parseDecimal("0")!)).toBe("0");
    expect(parseDecimal("1e9")).toBeNull();
    expect(parseDecimal("abc")).toBeNull();
  });
  it("adds beyond what a float holds exactly", () => {
    expect(addDecimal("9007199254740993", "9007199254740993")).toBe("18014398509481986");
    expect(addDecimal("1.25", "2.5")).toBe("3.75");
    expect(addDecimal(null, "7")).toBe("7");
  });
  it("multiplies tokens by the rate", () => {
    expect(mulDecimal("15460", "1000000")).toBe("15460000000");
    expect(mulDecimal("3", "0.5")).toBe("1.5");
    expect(combinedValue("1000000", "500", "2000")).toBe("2000000");
    expect(combinedValue("1000000", "500", "0")).toBe("1000000");
  });
  it("works out a rate per hour", () => {
    expect(perHour("1000", 1800)).toBe("2000");
    expect(perHour("1000", 0)).toBe("0");
  });
});

describe("amounts", () => {
  it("abbreviates as the game does", () => {
    expect(formatAmount("489550000000")).toBe("489.55B");
    expect(formatAmount("15460")).toBe("15.46K");
    expect(formatAmount("1505246845")).toBe("1.51B");
    expect(formatAmount("999")).toBe("999");
    expect(formatAmount("9999")).toBe("9,999");
    expect(formatAmount("12.5")).toBe("12.5");
    expect(formatAmount("999999")).toBe("1M");
    expect(formatAmount("1000000000000000")).toBe("1Qa");
    expect(formatAmount("-2500000")).toBe("-2.5M");
    expect(formatAmount(null)).toBe("–");
    expect(formatAmount("oops")).toBe("–");
  });
  it("writes money and exact values", () => {
    expect(formatMoney("489550000000")).toBe("$489.55B");
    expect(formatMoney("-1500")).toBe("-$1,500");
    expect(formatExact("489550000000")).toBe("489,550,000,000");
    expect(formatExact("1234.5678")).toBe("1,234.56");
    expect(formatExact("18014398509481986")).toBe("18,014,398,509,481,986");
  });
});

describe("times", () => {
  it("writes durations", () => {
    expect(formatDuration(45)).toBe("45s");
    expect(formatDuration(725)).toBe("12m 05s");
    expect(formatDuration(3 * 3600 + 7 * 60)).toBe("3h 07m");
    expect(formatDuration(2 * 86400 + 4 * 3600)).toBe("2d 4h");
    expect(formatDuration(null)).toBe("–");
    expect(formatDuration(1200)).toBe("20m");
    expect(formatDuration(7200)).toBe("2h");
  });
  it("says how long ago", () => {
    const now = 1_800_000_000_000;
    expect(timeAgo(now - 2000, now)).toBe("just now");
    expect(timeAgo(now - 45_000, now)).toBe("45s ago");
    expect(timeAgo(now - 12 * 60_000, now)).toBe("12 min ago");
    expect(timeAgo(now - 3 * 3_600_000, now)).toBe("3 h ago");
    expect(timeAgo(null, now)).toBe("never");
  });
});
