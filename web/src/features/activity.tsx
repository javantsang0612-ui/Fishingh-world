import type { ActivityItem } from "@shared/api-types.ts";
import { formatDayTime, formatFull, formatTime } from "../lib/format.ts";
import { cn } from "../lib/cn.ts";
import { Dot } from "../ui/StatusPill.tsx";
import type { Tone } from "../ui/StatusPill.tsx";

export const ACTIVITY_KIND_LABEL: Record<string, string> = {
  fishing_started: "Fishing started",
  fishing_stopped: "Fishing stopped",
  paused: "Paused",
  resumed: "Resumed",
  inventory_full: "Inventory full",
  sold: "Sold",
  island_changed: "Island changed",
  scoreboard_reset: "Scoreboard reset",
  ambiguous_reading: "Unclear scoreboard reading",
  error: "Routine error",
  retry: "Restarting",
  mc_connected: "Minecraft connected",
  mc_disconnected: "Minecraft disconnected",
  screenshot: "Screenshot",
  command: "Remote command",
  settings: "Settings",
  mod_started: "Mod started",
  device_online: "Game online",
  device_offline: "Game offline",
};

export function activityTone(item: Pick<ActivityItem, "kind" | "level">): Tone {
  if (item.level === "error") return "critical";
  if (item.level === "warn") return "warning";
  switch (item.kind) {
    case "fishing_started": case "resumed": case "device_online": case "mc_connected": return "good";
    case "sold": return "accent";
    case "fishing_stopped": case "paused": return "neutral";
    default: return "info";
  }
}

/** A list of activity lines, newest first. */
export function ActivityList({ items, dense = false, showDate = false }: { items: ActivityItem[]; dense?: boolean; showDate?: boolean }) {
  return (
    <ol className="divide-y divide-line">
      {items.map((item) => {
        const label = ACTIVITY_KIND_LABEL[item.kind] ?? item.kind;
        const same = item.text.trim().replace(/[.!]+$/, "").toLowerCase() === label.toLowerCase();
        return (
        <li key={item.id} className={cn("flex items-start gap-3", dense ? "py-2" : "py-2.5")}>
          <span className="mt-1.5"><Dot tone={activityTone(item)} /></span>
          <div className="min-w-0 flex-1">
            <div className="flex flex-wrap items-baseline gap-x-2">
              <span className="text-[13px] font-medium text-fg">{label}</span>
              {item.level !== "info" && <span className={cn("text-[11px] font-semibold uppercase", item.level === "error" ? "text-critical" : "text-warning")}>{item.level === "error" ? "Error" : "Warning"}</span>}
            </div>
            {!same && <p className={cn("break-words text-fg-2", dense ? "line-clamp-2 text-xs" : "text-[13px]")}>{item.text}</p>}
          </div>
          <time className="num shrink-0 pt-px text-xs text-fg-3" dateTime={new Date(item.ts).toISOString()} title={formatFull(item.ts)}>
            {showDate ? formatDayTime(item.ts) : formatTime(item.ts)}
          </time>
        </li>
        );
      })}
    </ol>
  );
}
