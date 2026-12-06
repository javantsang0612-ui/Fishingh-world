/**
 * Exact arithmetic on the decimal strings the backend sends for money and tokens.
 *
 * Totals on this server run into the trillions and beyond, which is past what a JavaScript number
 * holds exactly, so sums and the token conversion are done on big integers scaled by 10^6.
 */

const SCALE = 6;
const ONE = 10n ** BigInt(SCALE);

/** A decimal string as a big integer scaled by 10^6; null when it is not a plain decimal. */
export function parseDecimal(text: string | number | null | undefined): bigint | null {
  if (text === null || text === undefined) return null;
  const s = String(text).trim();
  const m = /^([+-])?(\d+)(?:\.(\d+))?$/.exec(s);
  if (!m) return null;
  const whole = BigInt(m[2]!);
  const frac = (m[3] ?? "").slice(0, SCALE).padEnd(SCALE, "0");
  const value = whole * ONE + BigInt(frac);
  return m[1] === "-" ? -value : value;
}

/** The scaled integer back as a decimal string, without trailing zeros. */
export function toDecimalString(value: bigint): string {
  const negative = value < 0n;
  const abs = negative ? -value : value;
  const whole = abs / ONE;
  const frac = (abs % ONE).toString().padStart(SCALE, "0").replace(/0+$/, "");
  return (negative ? "-" : "") + whole.toString() + (frac ? "." + frac : "");
}

/** a + b, both decimal strings; anything unreadable counts as zero. */
export function addDecimal(a: string | null | undefined, b: string | null | undefined): string {
  return toDecimalString((parseDecimal(a) ?? 0n) + (parseDecimal(b) ?? 0n));
}

/** a × b, both decimal strings, rounded down to six decimals. */
export function mulDecimal(a: string | null | undefined, b: string | null | undefined): string {
  return toDecimalString(((parseDecimal(a) ?? 0n) * (parseDecimal(b) ?? 0n)) / ONE);
}

/** Combined value: money + tokens × rate. */
export function combinedValue(
  money: string | null | undefined,
  tokens: string | null | undefined,
  rate: string | null | undefined,
): string {
  return addDecimal(money, mulDecimal(tokens, rate));
}

/** A decimal string as a number, for plotting only (charts do not need the last digits). */
export function toNumber(text: string | number | null | undefined): number {
  if (typeof text === "number") return Number.isFinite(text) ? text : 0;
  if (text === null || text === undefined) return 0;
  const n = Number(text);
  return Number.isFinite(n) ? n : 0;
}

/** amount per hour, given the seconds it was earned in; "0" when no time has passed. */
export function perHour(amount: string | null | undefined, seconds: number): string {
  const value = parseDecimal(amount);
  if (value === null || !(seconds > 0)) return "0";
  return toDecimalString((value * 3600n) / BigInt(Math.max(1, Math.round(seconds))));
}
