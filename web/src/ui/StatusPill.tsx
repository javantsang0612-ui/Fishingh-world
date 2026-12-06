import type { ReactNode } from "react";
import { cn } from "../lib/cn.ts";

export type Tone = "good" | "warning" | "serious" | "critical" | "info" | "neutral" | "accent";

const DOT: Record<Tone, string> = {
  good: "bg-good", warning: "bg-warning", serious: "bg-serious", critical: "bg-critical",
  info: "bg-info", neutral: "bg-fg-3", accent: "bg-accent",
};

/** A state, always as a coloured dot plus words: colour never carries it alone. */
export function StatusPill({
  tone, children, live = false, className, title,
}: { tone: Tone; children: ReactNode; live?: boolean; className?: string; title?: string }) {
  return (
    <span
      title={title}
      className={cn(
        "inline-flex h-6 max-w-full items-center gap-1.5 rounded-full border border-line-strong bg-raised px-2 text-xs font-medium text-fg",
        className,
      )}
    >
      <span className={cn("size-2 shrink-0 rounded-full", DOT[tone], live && "animate-pulse-dot")} aria-hidden />
      <span className="truncate">{children}</span>
    </span>
  );
}

/** Just the dot, for dense lists where the words stand next to it anyway. */
export function Dot({ tone, live = false }: { tone: Tone; live?: boolean }) {
  return <span className={cn("inline-block size-2 shrink-0 rounded-full", DOT[tone], live && "animate-pulse-dot")} aria-hidden />;
}
