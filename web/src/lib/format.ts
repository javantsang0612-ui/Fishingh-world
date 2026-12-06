import { parseDecimal, toDecimalString } from "./decimal.ts";

/** Short scale suffixes, a thousand apart, as the game writes them. */
const SUFFIXES = ["", "K", "M", "B", "T", "Qa", "Qi", "Sx", "Sp", "Oc", "No", "Dc"];

/**
 * An amount in short form: 1,234 stays whole, 489,550,000,000 becomes "489.55B".
 * Takes the backend's decimal strings (or a number) and never goes through a float for big values.
 */
export function formatAmount(value: string | number | null | undefined, digits = 2): string {
  if (value === null || value === undefined || value === "") return "–";
  const scaled = parseDecimal(typeof value === "number" ? numberToPlain(value) : value);
  if (scaled === null) return "–";
  const negative = scaled < 0n;
  const abs = negative ? -scaled : scaled;
  const whole = abs / 1_000_000n;
  const sign = negative ? "-" : "";
  if (whole < 10_000n) {
    // Small amounts in full, with decimals only when there are any worth showing.
    const n = Number(abs) / 1e6;
    const text = n.toLocaleString("en-US", { maximumFractionDigits: n < 100 ? 2 : 0 });
    return sign + text;
  }
  const wholeDigits = whole.toString().length;
  let tier = Math.floor((wholeDigits - 1) / 3);
  if (tier >= SUFFIXES.length) {
    const mantissa = Number(whole.toString().slice(0, 4)) / 1000;
    return `${sign}${mantissa.toFixed(2)}e${wholeDigits - 1}`;
  }
  const divisor = 10n ** BigInt(tier * 3);
  // Two more digits than shown, so the rounding is right.
  let shown = Number((whole * 10_000n) / divisor) / 10_000;
  if (Number(shown.toFixed(digits)) >= 1000 && tier + 1 < SUFFIXES.length) {
    tier += 1;
    shown = shown / 1000;
  }
  const text = shown.toFixed(digits).replace(/\.?0+$/, "");
  return `${sign}${text}${SUFFIXES[tier]}`;
}

/** An amount in full with thousands separators: "489,550,000,000". */
export function formatExact(value: string | number | null | undefined, maxDecimals = 2): string {
  if (value === null || value === undefined || value === "") return "–";
  const scaled = parseDecimal(typeof value === "number" ? numberToPlain(value) : value);
  if (scaled === null) return "–";
  const text = toDecimalString(scaled);
  const negative = text.startsWith("-");
  const [whole = "0", frac = ""] = (negative ? text.slice(1) : text).split(".");
  const grouped = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const decimals = frac.slice(0, maxDecimals).replace(/0+$/, "");
  return (negative ? "-" : "") + grouped + (decimals ? "." + decimals : "");
}

/** Money in short form with its sign: "$489.55B". */
export function formatMoney(value: string | number | null | undefined, digits = 2): string {
  const text = formatAmount(value, digits);
  if (text === "–") return text;
  return text.startsWith("-") ? "-$" + text.slice(1) : "$" + text;
}

/** A whole count with thousands separators. */
export function formatCount(value: number | string | null | undefined): string {
  if (value === null || value === undefined || value === "") return "–";
  const n = Number(value);
  if (!Number.isFinite(n)) return "–";
  return Math.round(n).toLocaleString("en-US");
}

/** A share between 0 and 1 as a percentage. */
export function formatPercent(share: number | null | undefined, digits = 0): string {
  if (share === null || share === undefined || !Number.isFinite(share)) return "–";
  return (share * 100).toFixed(digits) + "%";
}

/** A length of time: "45s", "12m 05s", "3h 07m", "2d 4h". */
export function formatDuration(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds) || seconds < 0) return "–";
  const s = Math.floor(seconds);
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return s % 60 === 0 ? `${m}m` : `${m}m ${String(s % 60).padStart(2, "0")}s`;
  const h = Math.floor(m / 60);
  if (h < 24) return m % 60 === 0 ? `${h}h` : `${h}h ${String(m % 60).padStart(2, "0")}m`;
  const d = Math.floor(h / 24);
  return h % 24 === 0 ? `${d}d` : `${d}d ${h % 24}h`;
}

/** How long ago a moment was, in words: "just now", "45s ago", "12 min ago", "3 h ago", "2 d ago". */
export function timeAgo(atMs: number | null | undefined, nowMs: number): string {
  if (atMs === null || atMs === undefined || !Number.isFinite(atMs) || atMs <= 0) return "never";
  const s = Math.floor((nowMs - atMs) / 1000);
  if (s < 5) return "just now";
  if (s < 60) return `${s}s ago`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min ago`;
  const h = Math.floor(m / 60);
  if (h < 48) return `${h} h ago`;
  return `${Math.floor(h / 24)} d ago`;
}

type Formats = { time: Intl.DateTimeFormat; timeSec: Intl.DateTimeFormat; day: Intl.DateTimeFormat; dayTime: Intl.DateTimeFormat; full: Intl.DateTimeFormat; date: Intl.DateTimeFormat };

function makeFormats(timeZone: string | undefined): Formats {
  const make = (o: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat(undefined, { ...o, timeZone });
  return {
    time: make({ hour: "2-digit", minute: "2-digit" }),
    timeSec: make({ hour: "2-digit", minute: "2-digit", second: "2-digit" }),
    day: make({ month: "short", day: "numeric" }),
    dayTime: make({ month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }),
    full: make({ year: "numeric", month: "short", day: "numeric", hour: "2-digit", minute: "2-digit", second: "2-digit" }),
    date: make({ weekday: "short", year: "numeric", month: "short", day: "numeric" }),
  };
}

let zone: string | undefined;
let formats = makeFormats(undefined);

/**
 * The zone times are shown in: the one chosen in the settings, or the browser's own. Times
 * arrive as UTC milliseconds; only the display uses a zone.
 */
export function setDisplayZone(timeZone: string | null): void {
  const next = timeZone && timeZone !== "browser" ? timeZone : undefined;
  if (next === zone) return;
  try {
    formats = makeFormats(next);
    zone = next;
  } catch {
    formats = makeFormats(undefined);
    zone = undefined;
  }
}

/** The zone the backend should cut days in: the display zone. */
export function displayZone(): string {
  return zone ?? localTimeZone();
}

export function formatTime(ms: number, seconds = false): string {
  return (seconds ? formats.timeSec : formats.time).format(new Date(ms));
}
export function formatDay(ms: number): string {
  return formats.day.format(new Date(ms));
}
export function formatDayTime(ms: number): string {
  return formats.dayTime.format(new Date(ms));
}
export function formatFull(ms: number): string {
  return formats.full.format(new Date(ms));
}
export function formatDate(ms: number): string {
  return formats.date.format(new Date(ms));
}

/** The viewer's time zone, for labels and for asking the backend for local days. */
export function localTimeZone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
  } catch {
    return "UTC";
  }
}

const partFormats = new Map<string, Intl.DateTimeFormat>();

/** The wall clock in `timeZone` at a moment, as numbers. */
function wallClock(ms: number, timeZone: string): { y: number; mo: number; d: number; h: number; mi: number; s: number } {
  let f = partFormats.get(timeZone);
  if (!f) {
    f = new Intl.DateTimeFormat("en-US", {
      timeZone, hourCycle: "h23", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit",
    });
    partFormats.set(timeZone, f);
  }
  const get: Record<string, number> = {};
  for (const part of f.formatToParts(new Date(ms))) if (part.type !== "literal") get[part.type] = Number(part.value);
  return { y: get.year!, mo: get.month!, d: get.day!, h: get.hour! % 24, mi: get.minute!, s: get.second! };
}

/** How far the wall clock in `timeZone` is ahead of UTC at a moment, in ms. */
function zoneOffset(ms: number, timeZone: string): number {
  const c = wallClock(ms, timeZone);
  const whole = Math.floor(ms / 1000) * 1000;
  return Date.UTC(c.y, c.mo - 1, c.d, c.h, c.mi, c.s) - whole;
}

const pad2 = (n: number) => String(n).padStart(2, "0");

/**
 * Value for an <input type="datetime-local"> ("2026-12-05T08:00"): the wall clock in the display
 * zone (or the zone given), the same zone every time on the page is shown in.
 */
export function toZoneInput(ms: number, timeZone: string = displayZone()): string {
  const c = wallClock(ms, timeZone);
  return `${String(c.y).padStart(4, "0")}-${pad2(c.mo)}-${pad2(c.d)}T${pad2(c.h)}:${pad2(c.mi)}`;
}

/**
 * The moment (UTC ms) a wall-clock time "YYYY-MM-DD" or "YYYY-MM-DDTHH:mm" stands for in the
 * display zone (or the zone given). NaN when the text is not such a time. In the hour a clock
 * is set back, the earlier of the two moments; in the hour it skips, the moment just after it.
 */
export function zoneInputToMs(text: string, timeZone: string = displayZone()): number {
  const m = /^(\d{4})-(\d{2})-(\d{2})(?:T(\d{2}):(\d{2})(?::(\d{2}))?)?$/.exec(text.trim());
  if (!m) return NaN;
  const [y, mo, d, h, mi, s] = [m[1], m[2], m[3], m[4] ?? "0", m[5] ?? "0", m[6] ?? "0"].map(Number) as [number, number, number, number, number, number];
  if (mo < 1 || mo > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || s > 59) return NaN;
  const asUtc = Date.UTC(y, mo - 1, d, h, mi, s);
  // The offset an hour or so either side tells which of them applies; try the earlier first.
  const before = asUtc - zoneOffset(asUtc - 86_400_000 / 2, timeZone);
  const after = asUtc - zoneOffset(asUtc + 86_400_000 / 2, timeZone);
  for (const candidate of before <= after ? [before, after] : [after, before]) {
    if (candidate + zoneOffset(candidate, timeZone) === asUtc) return candidate;
  }
  // A time the clock skips: the same wall clock with the offset from before the change.
  return Math.max(before, after);
}

/** One calendar day "YYYY-MM-DD" in the display zone (or the zone given), as [from, to) in UTC ms. */
export function zoneDayRange(day: string, timeZone: string = displayZone()): { from: number; to: number } | null {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(day);
  if (!m) return null;
  const next = new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3]) + 1));
  const nextDay = `${String(next.getUTCFullYear()).padStart(4, "0")}-${pad2(next.getUTCMonth() + 1)}-${pad2(next.getUTCDate())}`;
  const from = zoneInputToMs(day, timeZone);
  const to = zoneInputToMs(nextDay, timeZone);
  return Number.isFinite(from) && Number.isFinite(to) ? { from, to } : null;
}

/** A number without exponent notation, for the decimal parser. */
function numberToPlain(n: number): string {
  if (!Number.isFinite(n)) return "";
  if (Math.abs(n) < 1e15) return String(Math.round(n * 1e6) / 1e6);
  return BigInt(Math.round(n)).toString();
}
