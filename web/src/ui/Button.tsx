import type { ButtonHTMLAttributes, ReactNode } from "react";
import { cn } from "../lib/cn.ts";
import { Spinner } from "./Spinner.tsx";

type Variant = "primary" | "secondary" | "ghost" | "danger";
type Size = "sm" | "md" | "lg";

const VARIANT: Record<Variant, string> = {
  primary: "disabled:border-line disabled:bg-hover disabled:text-fg-2 bg-accent text-accent-ink hover:bg-accent-hover font-semibold border border-transparent",
  secondary: "bg-raised text-fg hover:bg-hover border border-line-strong",
  ghost: "bg-transparent text-fg-2 hover:text-fg hover:bg-hover border border-transparent",
  danger: "bg-transparent text-critical hover:bg-critical/10 border border-critical/50",
};

const SIZE: Record<Size, string> = {
  sm: "h-8 px-2.5 text-[13px] gap-1.5",
  md: "h-9 px-3.5 text-sm gap-2",
  // Large enough for a thumb.
  lg: "h-11 px-4 text-sm gap-2",
};

export interface ButtonProps extends ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: Variant;
  size?: Size;
  /** Shows a spinner and blocks further clicks. */
  busy?: boolean;
  icon?: ReactNode;
  block?: boolean;
}

export function Button({
  variant = "secondary", size = "md", busy = false, icon, block = false, className, children, disabled, type, ...rest
}: ButtonProps) {
  return (
    <button
      type={type ?? "button"}
      disabled={disabled || busy}
      aria-busy={busy || undefined}
      className={cn(
        "inline-flex select-none items-center justify-center whitespace-nowrap rounded-md transition-colors duration-100",
        "disabled:cursor-not-allowed disabled:opacity-45",
        VARIANT[variant], SIZE[size], block && "w-full", className,
      )}
      {...rest}
    >
      {busy ? <Spinner size={14} /> : icon}
      {children}
    </button>
  );
}
