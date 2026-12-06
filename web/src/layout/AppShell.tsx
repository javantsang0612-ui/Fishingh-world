import { useEffect, useState } from "react";
import type { ReactNode } from "react";
import { NavLink, useLocation } from "react-router-dom";
import { LogOut, Menu, X } from "lucide-react";
import { cn } from "../lib/cn.ts";
import { StatusPill } from "../ui/StatusPill.tsx";
import type { Tone } from "../ui/StatusPill.tsx";
import { NAV } from "./nav.ts";

export interface ShellStatus {
  tone: Tone;
  /** A few words: "Fishing", "Mod offline", "Reconnecting…". */
  label: string;
  /** One more line for the sidebar: the device's name, or when it was last seen. */
  detail?: string;
  /** Pulses while the data on screen is live. */
  live?: boolean;
}

export interface AppShellProps {
  status: ShellStatus;
  /** Something every page must show above its content (the offline warning). */
  banner?: ReactNode;
  onSignOut: () => void;
  children: ReactNode;
}

function Logo() {
  return (
    <span className="flex items-center gap-2.5">
      <svg width="24" height="24" viewBox="0 0 32 32" aria-hidden>
        <rect width="32" height="32" rx="6" className="fill-accent-soft" />
        <path d="M6 17c4-6 10-7 15-3l5-4v12l-5-4c-5 4-11 3-15-1z" fill="none" className="stroke-accent" strokeWidth="2.2" strokeLinejoin="round" />
        <circle cx="12" cy="15.5" r="1.4" className="fill-accent" />
      </svg>
      <span className="text-sm font-semibold tracking-tight text-fg">World Autofish</span>
    </span>
  );
}

/**
 * The frame around every page. Desktop: a fixed sidebar. Phone: a slim top bar with the state, and
 * a bottom bar within reach of a thumb for the pages used most; the rest open from "More".
 */
export function AppShell({ status, banner, onSignOut, children }: AppShellProps) {
  const location = useLocation();
  const [more, setMore] = useState(false);
  useEffect(() => setMore(false), [location.pathname]);
  const current = NAV.find((item) => (item.to === "/" ? location.pathname === "/" : location.pathname.startsWith(item.to)));
  const primary = NAV.filter((item) => item.primary);
  const secondaryActive = current !== undefined && !current.primary;

  return (
    <div className="min-h-dvh lg:pl-56">
      {/* Desktop sidebar */}
      <aside className="fixed inset-y-0 left-0 z-30 hidden w-56 flex-col border-r border-line bg-card lg:flex">
        <div className="flex h-14 items-center border-b border-line px-4"><Logo /></div>
        <nav className="flex-1 overflow-y-auto p-2" aria-label="Pages">
          {NAV.map((item) => (
            <NavLink
              key={item.to} to={item.to} end={item.to === "/"}
              className={({ isActive }) => cn(
                "relative mb-0.5 flex h-9 items-center gap-2.5 rounded-md px-3 text-[13px] font-medium transition-colors",
                isActive ? "bg-hover text-fg" : "text-fg-2 hover:bg-raised hover:text-fg",
              )}
            >
              {({ isActive }) => (
                <>
                  {isActive && <span className="absolute inset-y-2 left-0 w-0.5 rounded-full bg-accent" aria-hidden />}
                  <item.icon size={16} className={isActive ? "text-accent" : ""} />
                  {item.label}
                </>
              )}
            </NavLink>
          ))}
        </nav>
        <div className="border-t border-line p-3">
          <StatusPill tone={status.tone} live={status.live}>{status.label}</StatusPill>
          {status.detail !== undefined && <p className="mt-1.5 truncate text-xs text-fg-3" title={status.detail}>{status.detail}</p>}
          <button type="button" onClick={onSignOut}
            className="mt-3 flex h-8 w-full items-center gap-2 rounded-md px-2 text-[13px] text-fg-2 hover:bg-raised hover:text-fg">
            <LogOut size={15} /> Sign out
          </button>
        </div>
      </aside>

      {/* Phone top bar */}
      <header className="sticky top-0 z-30 flex h-12 items-center gap-3 border-b border-line bg-card/95 px-3 backdrop-blur lg:hidden">
        <span className="min-w-0 flex-1 truncate text-sm font-semibold text-fg">{current?.label ?? "World Autofish"}</span>
        <StatusPill tone={status.tone} live={status.live} className="shrink-0">{status.label}</StatusPill>
      </header>

      <main className="mx-auto w-full max-w-[1400px] px-3 pb-24 pt-4 sm:px-5 lg:px-6 lg:pb-8 lg:pt-6">
        {banner}
        {children}
      </main>

      {/* Phone bottom bar */}
      <nav className="safe-bottom fixed inset-x-0 bottom-0 z-40 border-t border-line bg-card/95 backdrop-blur lg:hidden" aria-label="Pages">
        <div className="grid h-14 grid-cols-5">
          {primary.map((item) => (
            <NavLink
              key={item.to} to={item.to} end={item.to === "/"}
              className={({ isActive }) => cn(
                "flex flex-col items-center justify-center gap-0.5 text-[11px] font-medium",
                isActive ? "text-accent" : "text-fg-2",
              )}
            >
              <item.icon size={19} />
              {item.short}
            </NavLink>
          ))}
          <button type="button" onClick={() => setMore((open) => !open)} aria-expanded={more} aria-controls="more-pages"
            className={cn("flex flex-col items-center justify-center gap-0.5 text-[11px] font-medium", more || secondaryActive ? "text-accent" : "text-fg-2")}>
            {more ? <X size={19} /> : <Menu size={19} />}
            More
          </button>
        </div>
      </nav>

      {/* Phone "More" sheet */}
      {more && (
        <div className="fixed inset-0 z-30 animate-fade-in bg-black/60 lg:hidden" onClick={() => setMore(false)}>
          <div id="more-pages" className="absolute inset-x-0 bottom-14 animate-rise rounded-t-lg border-t border-line-strong bg-card p-2 pb-3"
            style={{ marginBottom: "env(safe-area-inset-bottom, 0px)" }} onClick={(event) => event.stopPropagation()}>
            {NAV.filter((item) => !item.primary).map((item) => (
              <NavLink
                key={item.to} to={item.to}
                className={({ isActive }) => cn(
                  "flex h-12 items-center gap-3 rounded-md px-3 text-sm font-medium",
                  isActive ? "bg-hover text-fg" : "text-fg-2",
                )}
              >
                <item.icon size={18} /> {item.label}
              </NavLink>
            ))}
            <div className="my-1 border-t border-line" />
            {status.detail !== undefined && <p className="truncate px-3 py-1 text-xs text-fg-3">{status.detail}</p>}
            <button type="button" onClick={onSignOut} className="flex h-12 w-full items-center gap-3 rounded-md px-3 text-sm font-medium text-fg-2">
              <LogOut size={18} /> Sign out
            </button>
          </div>
        </div>
      )}
    </div>
  );
}

/** The frame for the pages before sign-in: one centred card. */
export function AuthShell({ title, hint, children }: { title: string; hint?: ReactNode; children: ReactNode }) {
  return (
    <div className="flex min-h-dvh items-center justify-center px-4 py-10">
      <div className="w-full max-w-sm">
        <div className="mb-6 flex justify-center"><Logo /></div>
        <div className="rounded-lg border border-line bg-card p-5">
          <h1 className="text-base font-semibold text-fg">{title}</h1>
          {hint !== undefined && <p className="mt-1 text-[13px] text-fg-2">{hint}</p>}
          <div className="mt-4">{children}</div>
        </div>
      </div>
    </div>
  );
}
