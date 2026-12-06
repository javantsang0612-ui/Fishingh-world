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

/** Value for an <input type="datetime-local"> in local time. */
export function toLocalInput(ms: number): string {
  const d = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

/** A number without exponent notation, for the decimal parser. */
function numberToPlain(n: number): string {
  if (!Number.isFinite(n)) return "";
  if (Math.abs(n) < 1e15) return String(Math.round(n * 1e6) / 1e6);
  return BigInt(Math.round(n)).toString();
}
