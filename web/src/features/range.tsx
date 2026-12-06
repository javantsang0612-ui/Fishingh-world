import { useState } from "react";
import { Button } from "../ui/Button.tsx";
import { Input, Segmented } from "../ui/Fields.tsx";
import { toZoneInput, zoneInputToMs } from "../lib/format.ts";

export type RangeKey = "session" | "1h" | "6h" | "24h" | "7d" | "30d" | "all" | "custom";

export interface Range {
  key: RangeKey;
  /** Only for custom. */
  from?: number;
  to?: number;
}

const HOUR = 3_600_000;
export const RANGE_MS: Partial<Record<RangeKey, number>> = { "1h": HOUR, "6h": 6 * HOUR, "24h": 24 * HOUR, "7d": 168 * HOUR, "30d": 720 * HOUR };

const OPTIONS: ReadonlyArray<{ value: RangeKey; label: string }> = [
  { value: "session", label: "Session" }, { value: "1h", label: "1h" }, { value: "6h", label: "6h" }, { value: "24h", label: "24h" },
  { value: "7d", label: "7d" }, { value: "30d", label: "30d" }, { value: "all", label: "All" }, { value: "custom", label: "Custom" },
];

/** Range buttons in one row, and two date fields when Custom is chosen (wall clock in the display zone). */
export function RangePicker({ value, onChange, allowSession = true }: { value: Range; onChange: (r: Range) => void; allowSession?: boolean }) {
  const [from, setFrom] = useState(() => toZoneInput(value.from ?? Date.now() - 24 * HOUR));
  const [to, setTo] = useState(() => toZoneInput(value.to ?? Date.now()));
  const fromMs = zoneInputToMs(from);
  const toMs = zoneInputToMs(to);
  const valid = Number.isFinite(fromMs) && Number.isFinite(toMs) && toMs > fromMs;
  return (
    <div className="flex flex-wrap items-center gap-2">
      <Segmented label="Time range" value={value.key} options={allowSession ? OPTIONS : OPTIONS.filter((o) => o.value !== "session")}
        onChange={(key) => onChange(key === "custom" ? { key, from: valid ? fromMs : Date.now() - 24 * HOUR, to: valid ? toMs : Date.now() } : { key })} />
      {value.key === "custom" && (
        <div className="flex flex-wrap items-center gap-2">
          <Input type="datetime-local" aria-label="From" className="h-8 w-auto text-xs" value={from} onChange={(e) => setFrom(e.target.value)} />
          <span className="text-xs text-fg-3">to</span>
          <Input type="datetime-local" aria-label="To" className="h-8 w-auto text-xs" value={to} onChange={(e) => setTo(e.target.value)} />
          <Button size="sm" disabled={!valid} onClick={() => onChange({ key: "custom", from: fromMs, to: toMs })}>Apply</Button>
        </div>
      )}
    </div>
  );
}
