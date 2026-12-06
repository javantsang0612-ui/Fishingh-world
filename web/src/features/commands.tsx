import { useCallback, useMemo, useState } from "react";
import type { ReactNode } from "react";
import {
  Camera, CircleDollarSign, Loader2, Pause, Play, RefreshCcw, RotateCcw, Square, Undo2,
} from "lucide-react";
import { CONTROL_COMMAND_TYPES } from "@shared/api-types.ts";
import type { CommandInfo, CommandResponse, CommandType } from "@shared/api-types.ts";
import { ApiError, api, errorText } from "../lib/api.ts";
import { live, useLive } from "../lib/live.ts";
import { deviceStatus } from "../lib/status.ts";
import type { Status } from "../lib/status.ts";
import { formatTime } from "../lib/format.ts";
import { cn } from "../lib/cn.ts";
import { Button } from "../ui/Button.tsx";
import { ConfirmDialog } from "../ui/Dialog.tsx";
import { useToast } from "../ui/Toast.tsx";
import { StatusPill } from "../ui/StatusPill.tsx";
import type { Tone } from "../ui/StatusPill.tsx";

export const COMMAND_LABEL: Record<CommandType, string> = {
  start: "Start", stop: "Stop", pause: "Pause", resume: "Resume", restart: "Restart routine",
  sell: "Sell inventory", return_to_spot: "Return to spot", screenshot: "Screenshot",
  reset_session: "Reset session stats", set_auto_screenshots: "Auto screenshots", chat: "Chat message", command: "Server command",
};

export const COMMAND_STATUS: Record<CommandInfo["status"], { label: string; tone: Tone }> = {
  pending: { label: "Pending", tone: "neutral" },
  received: { label: "Received", tone: "info" },
  executing: { label: "Executing", tone: "warning" },
  completed: { label: "Completed", tone: "good" },
  failed: { label: "Failed", tone: "critical" },
};

const UNFINISHED = new Set(["pending", "received", "executing"]);
const CONTROL = new Set<string>(CONTROL_COMMAND_TYPES);

export function isUnfinished(command: CommandInfo): boolean {
  return UNFINISHED.has(command.status);
}

/** The live status of the device plus a way to send it commands, shared by every page that has buttons. */
export function useRemote() {
  const snapshot = useLive();
  const toast = useToast();
  const overview = snapshot.overview;
  const device = overview?.device ?? null;
  const status: Status = deviceStatus(snapshot.link, device, overview?.state ?? null, overview?.stateAt ?? null);
  const [sending, setSending] = useState<Partial<Record<CommandType, boolean>>>({});

  const commands = useMemo(
    () => Object.values(snapshot.commands).filter((c) => c.deviceId === device?.id).sort((a, b) => b.createdAt - a.createdAt),
    [snapshot.commands, device?.id],
  );
  /** The control command still on its way, if any: only one may be (the backend refuses a second). */
  const busyControl = commands.find((c) => CONTROL.has(c.type) && isUnfinished(c)) ?? null;
  const busyScreenshot = commands.find((c) => c.type === "screenshot" && isUnfinished(c)) ?? null;
  const canSend = status.level !== "website_offline" && status.level !== "no_device" && status.level !== "device_offline";

  const send = useCallback(
    async (type: CommandType, args: Record<string, unknown> = {}, confirmed = false): Promise<CommandInfo | null> => {
      if (!device) return null;
      setSending((s) => ({ ...s, [type]: true }));
      try {
        const res = await api.post<CommandResponse>("/api/commands", { type, args, confirmed, deviceId: device.id });
        live.noteCommand(res.command);
        return res.command;
      } catch (error) {
        if (error instanceof ApiError && error.needsConfirmation) throw error;
        toast.error(errorText(error));
        return null;
      } finally {
        setSending((s) => ({ ...s, [type]: false }));
      }
    },
    [device, toast],
  );

  return { snapshot, device, status, commands, busyControl, busyScreenshot, canSend, sending, send };
}

interface Action {
  type: CommandType;
  label: string;
  icon: ReactNode;
  variant?: "primary" | "secondary" | "danger";
  /** Why it is off right now, for the tooltip; null when it can be pressed. */
  disabledWhy: string | null;
  confirm?: { title: string; text: string; label: string; danger?: boolean };
}

/**
 * The routine's buttons. Which ones are offered follows the routine's state (no Start while it
 * runs), every press shows its progress, and nothing can be pressed twice while it is on its way.
 */
export function ControlButtons({ compact = false }: { compact?: boolean }) {
  const { snapshot, status, busyControl, busyScreenshot, canSend, sending, send } = useRemote();
  const state = snapshot.overview?.state ?? null;
  const [confirm, setConfirm] = useState<Action | null>(null);
  const modStatus = state?.mod.status ?? "off";
  const running = status.level === "running" && modStatus !== "paused" && modStatus !== "retrying";
  const paused = modStatus === "paused";
  const inWorld = state?.inWorld === true;

  const offline = !canSend ? (status.level === "website_offline" ? "This page is reconnecting." : status.level === "no_device" ? "No game is paired." : "The game is offline.") : null;
  const busy = busyControl ? `Waiting for "${COMMAND_LABEL[busyControl.type]}" to finish.` : null;
  const why = (own: string | null) => offline ?? busy ?? own;

  const actions: Action[] = [
    running || paused
      ? { type: "stop", label: "Stop", icon: <Square size={15} />, variant: "secondary", disabledWhy: offline,
          confirm: { title: "Stop fishing?", text: "The routine stops and stays off until it is started again.", label: "Stop" } }
      : { type: "start", label: "Start", icon: <Play size={16} />, variant: "primary", disabledWhy: why(inWorld ? null : "Minecraft is not on the server.") },
    paused
      ? { type: "resume", label: "Resume", icon: <Play size={16} />, variant: "primary", disabledWhy: why(null) }
      : { type: "pause", label: "Pause", icon: <Pause size={16} />, disabledWhy: why(running ? null : "The routine is not running.") },
    { type: "sell", label: "Sell", icon: <CircleDollarSign size={16} />, disabledWhy: why(running ? (modStatus === "selling" ? "Already selling." : null) : "The routine is not running.") },
    { type: "return_to_spot", label: "Return to spot", icon: <Undo2 size={16} />, disabledWhy: why(running ? null : "The routine is not running.") },
    { type: "restart", label: "Restart", icon: <RotateCcw size={16} />, disabledWhy: why(inWorld ? null : "Minecraft is not on the server."),
      confirm: { title: "Restart the routine?", text: "The routine stops and starts again from the fishing landing (/fishing).", label: "Restart" } },
    { type: "screenshot", label: "Screenshot", icon: <Camera size={16} />, disabledWhy: offline ?? (busyScreenshot ? "A screenshot is being taken." : inWorld ? null : "Minecraft is not on the server.") },
  ];
  if (!compact) {
    actions.push({
      type: "reset_session", label: "Reset session stats", icon: <RefreshCcw size={15} />, disabledWhy: why(null),
      confirm: { title: "Reset the session statistics?", text: "The current session is closed and a new one begins. Lifetime totals and history are kept. Fishing is not interrupted.", label: "Reset", danger: true },
    });
  }

  const press = (action: Action) => {
    if (action.confirm) setConfirm(action);
    else void send(action.type);
  };

  return (
    <>
      <div className={cn("grid gap-2", compact ? "grid-cols-2 sm:grid-cols-3" : "grid-cols-2 sm:grid-cols-3 xl:grid-cols-4")}>
        {actions.map((action) => {
          const inFlight = sending[action.type] || (busyControl?.type === action.type) || (action.type === "screenshot" && busyScreenshot !== null);
          return (
            <Button
              key={action.type} size="lg" variant={action.variant ?? "secondary"} icon={action.icon}
              busy={inFlight} disabled={action.disabledWhy !== null} title={action.disabledWhy ?? undefined}
              onClick={() => press(action)}
            >
              {action.label}
            </Button>
          );
        })}
      </div>
      {busyControl && <CommandLine command={busyControl} className="mt-3" />}
      {!busyControl && offline && <p className="mt-3 text-xs text-fg-3">Commands are unavailable: {offline.toLowerCase()}</p>}
      <ConfirmDialog
        open={confirm !== null} onClose={() => setConfirm(null)} title={confirm?.confirm?.title ?? ""}
        confirmLabel={confirm?.confirm?.label} danger={confirm?.confirm?.danger}
        onConfirm={() => {
          if (confirm) void send(confirm.type);
          setConfirm(null);
        }}
      >
        {confirm?.confirm?.text}
      </ConfirmDialog>
    </>
  );
}

/** One command with its status, message and time. */
export function CommandLine({ command, className }: { command: CommandInfo; className?: string }) {
  const s = COMMAND_STATUS[command.status];
  const text = command.type === "chat" || command.type === "command" ? String((command.args as { text?: unknown }).text ?? "") : null;
  return (
    <div className={cn("flex items-start gap-3 rounded-md border border-line bg-raised px-3 py-2", className)}>
      <StatusPill tone={s.tone} live={isUnfinished(command)} className="mt-px shrink-0">
        {isUnfinished(command) && <Loader2 size={11} className="mr-0.5 inline animate-spin" />}
        {s.label}
      </StatusPill>
      <div className="min-w-0 flex-1">
        <div className="truncate text-[13px] font-medium text-fg">
          {COMMAND_LABEL[command.type]}
          {text && <span className="ml-1.5 font-mono text-xs font-normal text-fg-2">{command.type === "command" ? "/" : ""}{text}</span>}
        </div>
        {command.message && <div className={cn("text-xs", command.status === "failed" ? "text-critical" : "text-fg-2")}>{command.message}</div>}
      </div>
      <span className="num shrink-0 text-xs text-fg-3">{formatTime(command.createdAt, true)}</span>
    </div>
  );
}
