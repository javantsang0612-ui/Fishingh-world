import { useSyncExternalStore } from "react";
import { WS_CLOSE } from "@shared/api-types.ts";
import type {
  ActivityItem, ChatItem, CommandInfo, CommandsResponse, DashboardServerMessage, DeviceInfo, DeviceState, MeResponse, Overview,
  ScreenshotInfo, Settings,
} from "@shared/api-types.ts";
import { ApiError, api } from "./api.ts";
import { displayZone, setDisplayZone } from "./format.ts";

/** How the browser's link to the backend stands. */
export type LinkState = "connecting" | "live" | "reconnecting" | "signed_out" | "stopped";

export interface LiveSnapshot {
  link: LinkState;
  /** When the link last dropped, for "reconnecting since". */
  linkLostAt: number | null;
  /** Seconds until the next attempt, while reconnecting. */
  retryAt: number | null;
  /** Everything the backend sent in its init message, kept up to date by the pushes after it. */
  overview: Overview | null;
  /** backend clock - browser clock, so "x ago" uses the backend's time. */
  clockOffset: number;
  /** Commands by id: the recent ones, with their latest status. */
  commands: Record<string, CommandInfo>;
  /** Chat that arrived since the page opened (pages load older history themselves). */
  chat: ChatItem[];
}

type Listener = () => void;
type MessageListener = (message: DashboardServerMessage) => void;

const MAX_CHAT = 500;
const PING_AFTER_MS = 10_000;
const DEAD_AFTER_MS = 30_000;
/**
 * After this many connects in a row that closed before 'init' (a 1006 from a proxy, say), ask
 * the backend whether the sign-in is still valid, in case the 4401 close never reached us.
 */
const CHECK_SIGN_IN_AFTER = 3;

/**
 * The browser's end of /ws/dashboard: one socket for the whole app. It reconnects with growing
 * waits, sends a ping when the line has been quiet, and drops a socket that has gone silent, so
 * nothing on screen is presented as live once it no longer is.
 */
export class LiveStore {
  private snapshot: LiveSnapshot = {
    link: "stopped", linkLostAt: null, retryAt: null, overview: null, clockOffset: 0, commands: {}, chat: [],
  };
  private listeners = new Set<Listener>();
  private messageListeners = new Set<MessageListener>();
  private socket: WebSocket | null = null;
  private attempt = 0;
  private retryTimer: number | null = null;
  private beatTimer: number | null = null;
  private lastRecv = 0;
  private lastSent = 0;
  private running = false;
  private onSignedOut: (() => void) | null = null;
  /** The zone the current socket was opened with: the backend cuts "today" in it. */
  private openedZone: string | null = null;
  /** Connects in a row that closed before their 'init'. */
  private failedOpens = 0;

  getSnapshot = (): LiveSnapshot => this.snapshot;

  subscribe = (listener: Listener): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  /** Every message as it arrives, for pages that keep their own lists (chat history, activity). */
  onMessage(listener: MessageListener): () => void {
    this.messageListeners.add(listener);
    return () => this.messageListeners.delete(listener);
  }

  start(onSignedOut: () => void): void {
    this.onSignedOut = onSignedOut;
    if (this.running) return;
    this.running = true;
    this.attempt = 0;
    this.failedOpens = 0;
    this.set({ link: "connecting" });
    this.connect();
    document.addEventListener("visibilitychange", this.onVisible);
    window.addEventListener("online", this.onVisible);
  }

  stop(link: LinkState = "stopped"): void {
    this.running = false;
    document.removeEventListener("visibilitychange", this.onVisible);
    window.removeEventListener("online", this.onVisible);
    this.clearTimers();
    const socket = this.socket;
    this.socket = null;
    if (socket) {
      socket.onclose = null;
      socket.close(1000);
    }
    this.snapshot = { link, linkLostAt: null, retryAt: null, overview: null, clockOffset: 0, commands: {}, chat: [] };
    this.emit();
  }

  /** Reconnect at once (after a settings change of the time zone, or when the tab comes back). */
  reconnectNow(): void {
    if (!this.running) return;
    this.attempt = 0;
    const socket = this.socket;
    if (socket && socket.readyState <= WebSocket.OPEN) {
      socket.close(4000);
    } else {
      this.clearTimers();
      this.connect();
    }
  }

  /**
   * Settings this tab just saved: the display zone follows them at once, and the socket is
   * opened again if the backend now cuts days in another zone than the one it was opened with.
   */
  applySettings(settings: Settings): void {
    setDisplayZone(settings.timezone);
    if (this.running && this.socket && this.openedZone !== null && !sameZone(this.openedZone, displayZone())) this.reopen();
  }

  /** A command the page just sent: shown at once, before the push about it arrives. */
  noteCommand(command: CommandInfo): void {
    this.upsertCommand(command);
  }

  private onVisible = (): void => {
    if (document.visibilityState !== "visible" || !this.running) return;
    // A phone may have slept with the socket open: check it now rather than wait 30 s.
    if (this.socket?.readyState === WebSocket.OPEN) {
      this.send({ t: "ping", ts: Date.now() });
      if (Date.now() - this.lastRecv > DEAD_AFTER_MS) this.reconnectNow();
    } else if (this.snapshot.link === "reconnecting") {
      this.reconnectNow();
    }
  };

  private connect(): void {
    this.retryTimer = null;
    const scheme = location.protocol === "https:" ? "wss:" : "ws:";
    const zone = displayZone();
    const url = `${scheme}//${location.host}/ws/dashboard?tz=${encodeURIComponent(zone)}`;
    let socket: WebSocket;
    try {
      socket = new WebSocket(url);
    } catch {
      this.scheduleRetry();
      return;
    }
    this.socket = socket;
    this.openedZone = zone;
    let gotInit = false;
    socket.onopen = () => {
      this.lastRecv = Date.now();
      this.lastSent = Date.now();
      this.startBeat();
    };
    socket.onmessage = (event) => {
      this.lastRecv = Date.now();
      let message: DashboardServerMessage;
      try {
        message = JSON.parse(String(event.data)) as DashboardServerMessage;
      } catch {
        return;
      }
      if (message.t === "init") gotInit = true;
      this.handle(message);
    };
    socket.onclose = (event) => {
      if (this.socket !== socket) return;
      this.socket = null;
      this.stopBeat();
      if (event.code === WS_CLOSE.UNAUTHORIZED) {
        this.stop("signed_out");
        this.onSignedOut?.();
        return;
      }
      if (!this.running) return;
      if (!gotInit) {
        this.failedOpens += 1;
        if (this.failedOpens % CHECK_SIGN_IN_AFTER === 0) void this.checkSignIn();
      }
      this.scheduleRetry();
    };
  }

  /** Opens a new socket at once, without showing the link as lost (the old one is dropped quietly). */
  private reopen(): void {
    const socket = this.socket;
    this.socket = null;
    this.clearTimers();
    if (socket) {
      socket.onclose = null;
      socket.onmessage = null;
      socket.close(1000);
    }
    this.connect();
  }

  /** Connects keep failing before 'init': if the sign-in has gone, show the sign-in page instead of retrying forever. */
  private async checkSignIn(): Promise<void> {
    let signedIn: boolean;
    try {
      const me = await api.get<MeResponse>("/api/auth/me");
      signedIn = me.user !== null;
    } catch (error) {
      // Unreachable or failing: that is a connection problem, so keep retrying.
      if (!(error instanceof ApiError && error.status === 401)) return;
      signedIn = false;
    }
    if (signedIn || !this.running) return;
    this.stop("signed_out");
    this.onSignedOut?.();
  }

  private scheduleRetry(): void {
    // 1 s, 2 s, 4 s … up to 30 s, with a quarter either way so many tabs do not come back at once.
    const base = Math.min(30_000, 1000 * 2 ** Math.min(this.attempt, 5));
    const wait = Math.round(base * (0.75 + Math.random() * 0.5));
    this.attempt += 1;
    this.set({
      link: this.snapshot.overview ? "reconnecting" : "connecting",
      linkLostAt: this.snapshot.linkLostAt ?? Date.now(),
      retryAt: Date.now() + wait,
    });
    this.retryTimer = window.setTimeout(() => this.connect(), wait);
  }

  private startBeat(): void {
    this.stopBeat();
    this.beatTimer = window.setInterval(() => {
      const now = Date.now();
      if (now - this.lastRecv > DEAD_AFTER_MS) {
        this.socket?.close(4000);
        return;
      }
      if (now - this.lastRecv > PING_AFTER_MS && now - this.lastSent > PING_AFTER_MS) this.send({ t: "ping", ts: now });
    }, 2000);
  }

  private stopBeat(): void {
    if (this.beatTimer !== null) window.clearInterval(this.beatTimer);
    this.beatTimer = null;
  }

  private clearTimers(): void {
    this.stopBeat();
    if (this.retryTimer !== null) window.clearTimeout(this.retryTimer);
    this.retryTimer = null;
  }

  private send(message: unknown): void {
    if (this.socket?.readyState !== WebSocket.OPEN) return;
    this.socket.send(JSON.stringify(message));
    this.lastSent = Date.now();
  }

  private handle(message: DashboardServerMessage): void {
    const overview = this.snapshot.overview;
    switch (message.t) {
      case "ping":
        this.send({ t: "pong", ts: message.ts, now: Date.now() });
        break;
      case "pong":
        break;
      case "init": {
        this.attempt = 0;
        this.failedOpens = 0;
        setDisplayZone(message.overview.settings.timezone);
        if (this.openedZone !== null && !sameZone(this.openedZone, displayZone())) {
          // The socket was opened with another zone (the browser's, before the settings were
          // known), so its "today" and every totals push would be cut there: open it again.
          this.reopen();
          return;
        }
        const { commands, dropped } = rebuildCommands(this.snapshot.commands, message.overview.commands);
        this.set({
          link: "live", linkLostAt: null, retryAt: null, overview: message.overview,
          clockOffset: message.overview.serverTime - Date.now(), commands,
        });
        if (dropped.length && message.overview.device) void this.refetchCommands(message.overview.device.id, dropped);
        break;
      }
      case "state":
        if (overview && overview.device?.id === message.deviceId) {
          this.set({ overview: { ...overview, state: message.state, stateAt: message.stateAt } });
        }
        break;
      case "device":
        if (overview && (overview.device === null || overview.device.id === message.deviceId)) {
          this.set({ overview: { ...overview, device: message.device } });
        }
        break;
      case "activity":
        if (overview && overview.device?.id === message.deviceId) {
          const merged = mergeNewest(overview.activity, message.items, 10);
          this.set({ overview: { ...overview, activity: merged } });
        }
        break;
      case "chat":
        if (overview?.device?.id === message.deviceId) {
          const known = new Set(this.snapshot.chat.map((item) => item.id));
          const added = message.items.filter((item) => !known.has(item.id));
          if (added.length) this.set({ chat: [...this.snapshot.chat, ...added].slice(-MAX_CHAT) });
        }
        break;
      case "command":
        this.upsertCommand(message.command);
        break;
      case "screenshot":
        if (overview && overview.device?.id === message.deviceId) {
          if (message.action === "created") {
            const current = overview.latestScreenshot;
            if (!current || message.screenshot.takenAt >= current.takenAt) {
              this.set({ overview: { ...overview, latestScreenshot: message.screenshot } });
            }
          } else if (overview.latestScreenshot?.id === message.id) {
            this.set({ overview: { ...overview, latestScreenshot: null } });
          }
        }
        break;
      case "totals":
        if (overview && overview.device?.id === message.deviceId) {
          this.set({ overview: { ...overview, lifetime: message.lifetime, today: message.today, lastHour: message.lastHour } });
        }
        break;
      case "settings":
        if (overview) {
          this.set({ overview: { ...overview, settings: message.settings } });
          this.applySettings(message.settings);
        }
        break;
    }
    for (const listener of this.messageListeners) listener(message);
  }

  /**
   * Commands this tab still had as unfinished but the backend no longer does: they ended while the
   * socket was down. Their final status comes from the history; until then they are not shown.
   */
  private async refetchCommands(deviceId: string, ids: string[]): Promise<void> {
    try {
      const res = await api.get<CommandsResponse>("/api/commands", { deviceId, limit: 100 });
      const wanted = new Set(ids);
      for (const command of res.items) if (wanted.has(command.id)) this.upsertCommand(command);
    } catch {
      // Not shown is better than shown as still running; the Control page's history has them.
    }
  }

  private upsertCommand(command: CommandInfo): void {
    const old = this.snapshot.commands[command.id];
    // Statuses only move forward; a late push must not undo a newer one.
    if (old && rank(old.status) > rank(command.status)) return;
    const commands = { ...this.snapshot.commands, [command.id]: command };
    const ids = Object.keys(commands);
    if (ids.length > 200) {
      ids.sort((a, b) => commands[a]!.createdAt - commands[b]!.createdAt);
      for (const id of ids.slice(0, ids.length - 200)) delete commands[id];
    }
    this.set({ commands });
  }

  private set(patch: Partial<LiveSnapshot>): void {
    this.snapshot = { ...this.snapshot, ...patch };
    this.emit();
  }

  private emit(): void {
    for (const listener of this.listeners) listener();
  }
}

/** How far a command has got: statuses only move forward. */
export function rank(status: CommandInfo["status"]): number {
  return { pending: 0, received: 1, executing: 2, completed: 3, failed: 3 }[status];
}

/** Of a cached command and a fresher copy from the backend, the one further along (the backend's on a tie). */
export function newerCommand(cached: CommandInfo | undefined, row: CommandInfo): CommandInfo {
  return cached && rank(cached.status) > rank(row.status) ? cached : row;
}

/**
 * The command map after an 'init': `unfinished` is everything the backend still has as pending,
 * received or executing. Finished entries stay; an unfinished one the backend no longer lists
 * ended while the socket was down, so it is dropped (and returned, to fetch its final status).
 */
export function rebuildCommands(
  old: Record<string, CommandInfo>, unfinished: CommandInfo[],
): { commands: Record<string, CommandInfo>; dropped: string[] } {
  const listed = new Set(unfinished.map((c) => c.id));
  const commands: Record<string, CommandInfo> = {};
  const dropped: string[] = [];
  for (const [id, command] of Object.entries(old)) {
    if (rank(command.status) < 3 && !listed.has(id)) dropped.push(id);
    else commands[id] = command;
  }
  for (const command of unfinished) commands[command.id] = newerCommand(commands[command.id], command);
  return { commands, dropped };
}

function sameZone(a: string, b: string): boolean {
  return a.toLowerCase() === b.toLowerCase();
}

function mergeNewest(old: ActivityItem[], added: ActivityItem[], keep: number): ActivityItem[] {
  const byId = new Map<string, ActivityItem>();
  for (const item of [...added, ...old]) if (!byId.has(item.id)) byId.set(item.id, item);
  return [...byId.values()].sort((a, b) => b.ts - a.ts).slice(0, keep);
}

export const live = new LiveStore();

export function useLive(): LiveSnapshot {
  return useSyncExternalStore(live.subscribe, live.getSnapshot);
}

/** Shortcuts used by most pages. */
export function useOverview(): {
  overview: Overview | null; device: DeviceInfo | null; state: DeviceState | null; settings: Settings | null;
  latestScreenshot: ScreenshotInfo | null;
} {
  const { overview } = useLive();
  return {
    overview,
    device: overview?.device ?? null,
    state: overview?.state ?? null,
    settings: overview?.settings ?? null,
    latestScreenshot: overview?.latestScreenshot ?? null,
  };
}
