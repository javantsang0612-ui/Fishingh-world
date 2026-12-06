import { describe, expect, it } from "vitest";
import { toZoneInput, zoneDayRange, zoneInputToMs } from "./format.ts";

const iso = (ms: number) => new Date(ms).toISOString();

describe("wall clock in the display zone", () => {
  it("reads a datetime-local value in the given zone, not the browser's", () => {
    expect(iso(zoneInputToMs("2026-12-05T08:00", "Europe/Berlin"))).toBe("2026-12-05T07:00:00.000Z");
    expect(iso(zoneInputToMs("2026-07-05T08:00", "Europe/Berlin"))).toBe("2026-07-05T06:00:00.000Z");
    expect(iso(zoneInputToMs("2026-12-05T08:00", "America/New_York"))).toBe("2026-12-05T13:00:00.000Z");
    expect(iso(zoneInputToMs("2026-12-05T08:00", "Asia/Kolkata"))).toBe("2026-12-05T02:30:00.000Z");
    expect(iso(zoneInputToMs("2026-12-05", "UTC"))).toBe("2026-12-05T00:00:00.000Z");
    expect(zoneInputToMs("", "UTC")).toBeNaN();
    expect(zoneInputToMs("2026-13-05T08:00", "UTC")).toBeNaN();
  });
  it("writes a moment as the wall clock in the given zone", () => {
    const ms = Date.parse("2026-12-05T23:30:00Z");
    expect(toZoneInput(ms, "Europe/Berlin")).toBe("2026-12-06T00:30");
    expect(toZoneInput(ms, "America/New_York")).toBe("2026-12-05T18:30");
    expect(toZoneInput(ms, "UTC")).toBe("2026-12-05T23:30");
  });
  it("round-trips", () => {
    for (const zone of ["Europe/Berlin", "America/New_York", "Australia/Lord_Howe", "Asia/Kathmandu", "UTC"]) {
      for (const text of ["2026-01-15T00:00", "2026-06-30T23:59", "2026-12-05T12:34"]) {
        expect(toZoneInput(zoneInputToMs(text, zone), zone)).toBe(text);
      }
    }
  });
  it("handles the days the clocks change", () => {
    // Berlin sets the clock back at 03:00 CEST on 2026-10-25: 02:30 happens twice; the first is taken.
    expect(iso(zoneInputToMs("2026-10-25T02:30", "Europe/Berlin"))).toBe("2026-10-25T00:30:00.000Z");
    // On 2026-03-29 it skips 02:00-03:00: 02:30 becomes 03:30 CEST.
    expect(iso(zoneInputToMs("2026-03-29T02:30", "Europe/Berlin"))).toBe("2026-03-29T01:30:00.000Z");
    expect(iso(zoneInputToMs("2026-03-29T03:00", "Europe/Berlin"))).toBe("2026-03-29T01:00:00.000Z");
  });
  it("gives a calendar day in the zone as [midnight, next midnight)", () => {
    const day = zoneDayRange("2026-12-05", "Europe/Berlin")!;
    expect(iso(day.from)).toBe("2026-12-04T23:00:00.000Z");
    expect(iso(day.to)).toBe("2026-12-05T23:00:00.000Z");
    // A day the clock is set back has 25 hours, not 24.
    const long = zoneDayRange("2026-10-25", "Europe/Berlin")!;
    expect((long.to - long.from) / 3_600_000).toBe(25);
    const short = zoneDayRange("2026-03-29", "Europe/Berlin")!;
    expect((short.to - short.from) / 3_600_000).toBe(23);
    // Month and year ends.
    expect(iso(zoneDayRange("2026-12-31", "UTC")!.to)).toBe("2027-01-01T00:00:00.000Z");
    expect(zoneDayRange("", "UTC")).toBeNull();
  });
});
