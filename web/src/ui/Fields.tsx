import { useId } from "react";
import type { InputHTMLAttributes, ReactNode, SelectHTMLAttributes, TextareaHTMLAttributes } from "react";
import { cn } from "../lib/cn.ts";

const CONTROL =
  "h-9 w-full rounded-md border border-line-strong bg-page px-3 text-sm text-fg placeholder:text-fg-3 " +
  "transition-colors hover:border-fg-3 focus:border-accent focus:outline-none disabled:cursor-not-allowed disabled:opacity-50";

export function Input({ className, ...rest }: InputHTMLAttributes<HTMLInputElement>) {
  return <input className={cn(CONTROL, className)} {...rest} />;
}

export function Textarea({ className, ...rest }: TextareaHTMLAttributes<HTMLTextAreaElement>) {
  return <textarea className={cn(CONTROL, "h-auto min-h-20 py-2", className)} {...rest} />;
}

export function Select({ className, children, ...rest }: SelectHTMLAttributes<HTMLSelectElement>) {
  return (
    <select className={cn(CONTROL, "appearance-none bg-[length:16px] bg-[right_10px_center] bg-no-repeat pr-8", className)}
      style={{ backgroundImage: "url(\"data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='%23a1aab2' stroke-width='2'%3E%3Cpath d='m6 9 6 6 6-6'/%3E%3C/svg%3E\")" }}
      {...rest}
    >
      {children}
    </select>
  );
}

/** A labelled control with an optional hint and error line. Pass the control as a function of its id. */
export function Field({
  label, hint, error, children, className,
}: { label: ReactNode; hint?: ReactNode; error?: ReactNode; children: (id: string) => ReactNode; className?: string }) {
  const id = useId();
  return (
    <div className={cn("min-w-0", className)}>
      <label htmlFor={id} className="mb-1 block text-[13px] font-medium text-fg">{label}</label>
      {children(id)}
      {error ? <p className="mt-1 text-xs text-critical" role="alert">{error}</p>
        : hint ? <p className="mt-1 text-xs text-fg-3">{hint}</p> : null}
    </div>
  );
}

/** An on/off switch with its label; the whole row is the hit target. */
export function Switch({
  checked, onChange, label, hint, disabled = false,
}: { checked: boolean; onChange: (next: boolean) => void; label: ReactNode; hint?: ReactNode; disabled?: boolean }) {
  const id = useId();
  return (
    <div className={cn("flex min-h-11 items-center justify-between gap-4 py-1.5", disabled && "opacity-50")}>
      <label htmlFor={id} className="min-w-0 flex-1">
        <span className="block text-[13px] font-medium text-fg">{label}</span>
        {hint !== undefined && <span className="block text-xs text-fg-3">{hint}</span>}
      </label>
      <button
        id={id} type="button" role="switch" aria-checked={checked} disabled={disabled}
        onClick={() => onChange(!checked)}
        className={cn(
          "relative h-6 w-11 shrink-0 rounded-full border transition-colors duration-150",
          checked ? "border-accent bg-accent" : "border-line-strong bg-raised",
        )}
      >
        <span
          className={cn(
            "absolute left-0 top-[2px] size-[18px] rounded-full transition-transform duration-150",
            checked ? "translate-x-[22px] bg-white" : "translate-x-[2px] bg-fg-2",
          )}
        />
      </button>
    </div>
  );
}

/** A row of mutually exclusive choices (time ranges, layouts). */
export function Segmented<T extends string>({
  value, onChange, options, label, className,
}: { value: T; onChange: (next: T) => void; options: ReadonlyArray<{ value: T; label: string }>; label: string; className?: string }) {
  return (
    <div role="radiogroup" aria-label={label}
      className={cn("inline-flex max-w-full overflow-x-auto rounded-md border border-line-strong bg-page p-0.5", className)}>
      {options.map((option) => {
        const active = option.value === value;
        return (
          <button
            key={option.value} type="button" role="radio" aria-checked={active}
            onClick={() => onChange(option.value)}
            className={cn(
              "h-7 shrink-0 rounded-sm px-2.5 text-xs font-medium transition-colors",
              active ? "bg-hover text-fg" : "text-fg-2 hover:text-fg",
            )}
          >
            {option.label}
          </button>
        );
      })}
    </div>
  );
}
