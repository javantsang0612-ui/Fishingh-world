import type { DeviceInfo, DeviceState, ModStatus } from "@shared/api-types.ts";
import type { Tone } from "../ui/StatusPill.tsx";
import type { LinkState } from "./live.ts";

/**
 * Where the chain website → backend → game → server → routine is broken, if anywhere.
 * The order matters: each level only means something when the one before it works.
 */
export type Level =
  | "website_offline" //  this browser has lost the backend
  | "no_device" //        nothing paired yet
  | "device_offline" //   the game (or the computer) is not connected to the backend
  | "not_in_world" //     the game runs but is not on the server
  | "mod_off" //          on the server, routine switched off
  | "running"; //         the routine is doing something

export interface Status {
  level: Level;
  tone: Tone;
  /** A few words for pills: "Fishing", "Game offline". */
  label: string;
  /** One sentence that says what this means and what to do. */
  explain: string;
  /** True when the numbers on screen are the last known ones rather than live. */
  stale: boolean;
  /** The data's age reference: when the last state arrived. */
  since: number | null;
  /** The routine's own state, when the level is mod_off or running. */
  activity: ModStatus | string | null;
}

const ACTIVITY: Record<string, { label: string; tone: Tone }> = {
  fishing: { label: "Fishing", tone: "good" },
  selling: { label: "Selling", tone: "info" },
  walking: { label: "Walking", tone: "info" },
  returning: { label: "Returning", tone: "info" },
  busy: { label: "Busy", tone: "info" },
  mining: { label: "Mining", tone: "info" },
  paused: { label: "Paused", tone: "warning" },
  retrying: { label: "Restarting", tone: "warning" },
  error: { label: "Error", tone: "critical" },
  off: { label: "Stopped", tone: "neutral" },
};

export function activityLabel(status: string | null | undefined): string {
  if (!status) return "Unknown";
  return ACTIVITY[status]?.label ?? status.charAt(0).toUpperCase() + status.slice(1);
}

export function deviceStatus(
  link: LinkState, device: DeviceInfo | null, state: DeviceState | null, stateAt: number | null,
): Status {
  const base = { since: stateAt, activity: state?.mod.status ?? null };
  if (link !== "live") {
    return {
      ...base, level: "website_offline", tone: "warning", stale: true,
      label: link === "connecting" ? "Connecting…" : "Reconnecting…",
      explain: "This page has lost its connection to the server. The figures below are the last ones received and may be out of date.",
    };
  }
  if (!device) {
    return {
      ...base, level: "no_device", tone: "neutral", stale: false, label: "No device",
      explain: "No game is paired yet. Create a pairing code in Settings and enter it in the mod's online settings.",
    };
  }
  if (!device.online) {
    return {
      ...base, level: "device_offline", tone: "critical", stale: true, since: device.lastSeenAt ?? stateAt,
      label: "Game offline",
      explain: "The game is not connected: Minecraft is closed, the computer is off or asleep, or its internet is down. Commands cannot be delivered.",
    };
  }
  if (!state) {
    return {
      ...base, level: "not_in_world", tone: "warning", stale: false, label: "Waiting for game",
      explain: "The game is connected but has not reported its state yet.",
    };
  }
  if (!state.inWorld) {
    return {
      ...base, level: "not_in_world", tone: "warning", stale: false, label: "Not on server",
      explain: "Minecraft is running but not connected to the server (main menu, kicked, or connecting).",
    };
  }
  const status = state.mod.status;
  if (status === "off" || !state.mod.enabled && status !== "paused" && status !== "retrying") {
    return {
      ...base, level: "mod_off", tone: "neutral", stale: false, label: "Stopped",
      explain: "The game is on the server, but the fishing routine is switched off.",
    };
  }
  const known = ACTIVITY[status];
  const label = known?.label ?? activityLabel(status);
  return {
    ...base, level: "running", tone: known?.tone ?? "info", stale: false, label,
    explain: extraDetail(state.mod.detail, label) ?? "The routine is running.",
  };
}

/** The routine's own detail line, unless it only repeats the label beside it. */
export function extraDetail(detail: string | null | undefined, label: string): string | null {
  const d = (detail ?? "").trim();
  return d && d.toLowerCase() !== label.trim().toLowerCase() ? d : null;
}
