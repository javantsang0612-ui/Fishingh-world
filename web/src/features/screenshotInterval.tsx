import { useState } from "react";
import { Field, Input, Select } from "../ui/Fields.tsx";

export const INTERVAL_CHOICES = [1, 5, 10, 15, 20, 30, 60];

/** Interval picker: the usual choices, or any number of minutes (1 to 1440). */
export function IntervalPicker({ valueSec, onChange, disabled }: { valueSec: number; onChange: (sec: number) => void; disabled?: boolean }) {
  const minutes = Math.round(valueSec / 60);
  const preset = INTERVAL_CHOICES.includes(minutes);
  const [custom, setCustom] = useState(!preset);
  const [text, setText] = useState(String(minutes));
  const customValid = /^\d+$/.test(text) && Number(text) >= 1 && Number(text) <= 1440;
  return (
    <div className="grid gap-3 sm:grid-cols-2">
      <Field label="Interval">
        {(id) => (
          <Select id={id} disabled={disabled} value={custom ? "custom" : String(minutes)}
            onChange={(e) => {
              if (e.target.value === "custom") {
                setCustom(true);
                return;
              }
              setCustom(false);
              onChange(Number(e.target.value) * 60);
            }}>
            {INTERVAL_CHOICES.map((m) => <option key={m} value={m}>{m === 60 ? "1 hour" : m === 1 ? "1 minute" : `${m} minutes`}</option>)}
            <option value="custom">Custom…</option>
          </Select>
        )}
      </Field>
      {custom && (
        <Field label="Minutes" error={!customValid ? "A whole number from 1 to 1440." : undefined}>
          {(id) => (
            <Input id={id} inputMode="numeric" value={text} disabled={disabled} onChange={(e) => setText(e.target.value)}
              onBlur={() => customValid && Number(text) * 60 !== valueSec && onChange(Number(text) * 60)}
              onKeyDown={(e) => e.key === "Enter" && customValid && onChange(Number(text) * 60)} />
          )}
        </Field>
      )}
    </div>
  );
}

/** An interval in words: "20 minutes", "1 hour", "1 h 30 min". */
export function intervalLabel(sec: number): string {
  const m = Math.max(1, Math.round(sec / 60));
  if (m === 1) return "1 minute";
  if (m < 60) return `${m} minutes`;
  const h = Math.floor(m / 60);
  const rest = m % 60;
  if (rest === 0) return h === 1 ? "1 hour" : `${h} hours`;
  return `${h} h ${rest} min`;
}
