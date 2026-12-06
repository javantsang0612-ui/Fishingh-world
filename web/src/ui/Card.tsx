import type { ReactNode } from "react";
import { cn } from "../lib/cn.ts";

export interface CardProps {
  title?: ReactNode;
  /** A short note under or beside the title. */
  hint?: ReactNode;
  /** Controls at the right of the header. */
  actions?: ReactNode;
  children?: ReactNode;
  className?: string;
  /** Classes for the body under the header, e.g. to let a list fill the card. */
  bodyClassName?: string;
  /** No inner padding, for tables and lists that run edge to edge. */
  flush?: boolean;
}

export function Card({ title, hint, actions, children, className, bodyClassName, flush = false }: CardProps) {
  const header = title !== undefined || actions !== undefined;
  return (
    <section className={cn("rounded-lg border border-line bg-card min-w-0", className)}>
      {header && (
        <header className="flex min-h-11 flex-wrap items-center gap-x-3 gap-y-1 border-b border-line px-4 py-2">
          <div className="min-w-0 flex-1">
            {title !== undefined && <h2 className="truncate text-[13px] font-semibold text-fg">{title}</h2>}
            {hint !== undefined && <p className="truncate text-xs text-fg-3">{hint}</p>}
          </div>
          {actions !== undefined && <div className="flex shrink-0 items-center gap-2">{actions}</div>}
        </header>
      )}
      <div className={cn(flush ? "" : "p-4", bodyClassName)}>{children}</div>
    </section>
  );
}

/** A headline number with its label. Not a chart: one value that should be read at a glance. */
export function Stat({
  label, value, sub, title, className,
}: { label: ReactNode; value: ReactNode; sub?: ReactNode; title?: string; className?: string }) {
  return (
    <div className={cn("min-w-0 rounded-lg border border-line bg-card px-4 py-3", className)} title={title}>
      <div className="label-caps truncate">{label}</div>
      <div className="num mt-1 truncate text-[22px] font-semibold leading-7 text-fg">{value}</div>
      {sub !== undefined && <div className="num mt-0.5 truncate text-xs text-fg-2">{sub}</div>}
    </div>
  );
}

/** A label and its value on one row, for detail lists. */
export function Row({ label, children, title }: { label: ReactNode; children: ReactNode; title?: string }) {
  return (
    <div className="flex items-baseline justify-between gap-4 py-1.5" title={title}>
      <dt className="shrink-0 text-[13px] text-fg-2">{label}</dt>
      <dd className="num min-w-0 truncate text-right text-[13px] text-fg">{children}</dd>
    </div>
  );
}

export function PageHeader({ title, hint, actions }: { title: string; hint?: ReactNode; actions?: ReactNode }) {
  return (
    <div className="mb-4 flex flex-wrap items-end justify-between gap-3">
      <div className="min-w-0">
        <h1 className="text-lg font-semibold leading-6 text-fg">{title}</h1>
        {hint !== undefined && <p className="mt-0.5 text-[13px] text-fg-2">{hint}</p>}
      </div>
      {actions !== undefined && <div className="flex flex-wrap items-center gap-2">{actions}</div>}
    </div>
  );
}

export function Empty({ title, children, icon }: { title: string; children?: ReactNode; icon?: ReactNode }) {
  return (
    <div className="flex flex-col items-center justify-center px-6 py-10 text-center">
      {icon !== undefined && <div className="mb-3 text-fg-3">{icon}</div>}
      <div className="text-sm font-medium text-fg">{title}</div>
      {children !== undefined && <div className="mt-1 max-w-sm text-[13px] text-fg-2">{children}</div>}
    </div>
  );
}

/** A notice across the top of a page or card: something the viewer has to know before reading on. */
export function Banner({
  tone = "warning", title, children, actions,
}: { tone?: "warning" | "critical" | "info" | "good"; title: ReactNode; children?: ReactNode; actions?: ReactNode }) {
  const bar = { warning: "bg-warning", critical: "bg-critical", info: "bg-info", good: "bg-good" }[tone];
  return (
    <div role={tone === "critical" ? "alert" : "status"} className="relative mb-4 overflow-hidden rounded-lg border border-line-strong bg-raised py-2.5 pl-4 pr-3">
      <span className={cn("absolute inset-y-0 left-0 w-1", bar)} aria-hidden />
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <div className="min-w-0 flex-1">
          <div className="text-[13px] font-semibold text-fg">{title}</div>
          {children !== undefined && <div className="mt-0.5 text-[13px] text-fg-2">{children}</div>}
        </div>
        {actions}
      </div>
    </div>
  );
}
