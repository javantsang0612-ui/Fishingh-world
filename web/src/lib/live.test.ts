import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { CommandInfo, DashboardServerMessage, Overview, Settings } from "@shared/api-types.ts";
import { LiveStore, newerCommand, rebuildCommands } from "./live.ts";
import { displayZone, setDisplayZone } from "./format.ts";

function command(id: string, status: CommandInfo["status"], extra: Partial<CommandInfo> = {}): CommandInfo {
  return {
    id, deviceId: "dev", seq: 1, type: "sell", args: {}, status, message: null, createdAt: 1, expiresAt: 2, sentAt: null,
    receivedAt: null, executingAt: null, finishedAt: null, username: "u", ip: null, userAgent: null, ...extra,
  };
}

describe("command map after a reconnect", () => {
  it("drops unfinished commands the backend no longer lists, keeps finished ones, overlays the fresh list", () => {
    const old = {
      a: command("a", "executing"), // ended while the socket was down
      b: command("b", "completed"),
      c: command("c", "pending"), // still unfinished on the backend
      d: command("d", "failed"),
    };
    const { commands, dropped } = rebuildCommands(old, [command("c", "received"), command("e", "pending")]);
    expect(dropped).toEqual(["a"]);
    expect(Object.keys(commands).sort()).toEqual(["b", "c", "d", "e"]);
    expect(commands.c!.status).toBe("received");
    expect(commands.b!.status).toBe("completed");
  });
  it("never moves a status back", () => {
    const { commands } = rebuildCommands({ c: command("c", "executing") }, [command("c", "received")]);
    expect(commands.c!.status).toBe("executing");
  });
  it("lets a fresher history row win over a stale cached entry", () => {
    expect(newerCommand(command("a", "executing"), command("a", "completed")).status).toBe("completed");
    expect(newerCommand(command("a", "completed"), command("a", "executing")).status).toBe("completed");
    expect(newerCommand(undefined, command("a", "pending")).status).toBe("pending");
    const row = command("a", "failed", { message: "backend restarted" });
    expect(newerCommand(command("a", "completed"), row)).toBe(row);
  });
});

// --- The store itself, against a fake socket and fetch. ---

class FakeSocket {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSING = 2;
  static CLOSED = 3;
  static all: FakeSocket[] = [];
  readyState = FakeSocket.CONNECTING;
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onclose: ((e: { code: number }) => void) | null = null;
  sent: unknown[] = [];
  closedWith: number | null = null;
  constructor(readonly url: string) {
    FakeSocket.all.push(this);
  }
  send(data: string) {
    this.sent.push(JSON.parse(data));
  }
  close(code: number) {
    this.closedWith = code;
    this.readyState = FakeSocket.CLOSED;
  }
  open() {
    this.readyState = FakeSocket.OPEN;
    this.onopen?.();
  }
  receive(message: DashboardServerMessage) {
    this.onmessage?.({ data: JSON.stringify(message) });
  }
  drop(code = 1006) {
    this.readyState = FakeSocket.CLOSED;
    this.onclose?.({ code });
  }
  get tz(): string {
    return new URL(this.url).searchParams.get("tz")!;
  }
}

function settings(timezone: string): Settings {
  return {
    tokenRate: "0", autoScreenshots: false, screenshotIntervalSec: 300, screenshotRetentionDays: 7, chatRetentionDays: 7,
    activityRetentionDays: 30, forwardChat: true, earningsSource: "scoreboard", moneyLabel: "Money", tokenLabel: "Tokens",
    allowedCommands: [], allowAnyCommand: false, dangerousCommands: [], timezone,
    notifications: { kinds: {} as Settings["notifications"]["kinds"], discordWebhookSet: false, discordWebhookMasked: null },
  };
}

function overview(timezone: string, tz: string, commands: CommandInfo[] = []): Overview {
  const zero = { money: "0", tokens: "0", fish: 0, sold: 0, sales: 0 } as unknown as Overview["today"];
  return {
    serverTime: Date.now(), device: { id: "dev" } as Overview["device"], state: null, stateAt: null,
    lifetime: zero as unknown as Overview["lifetime"], today: zero, lastHour: zero, latestScreenshot: null, activity: [],
    commands, settings: settings(timezone), tz,
  };
}

describe("live store", () => {
  let fetchCalls: string[];
  let fetchAnswer: (url: string) => { status: number; body: unknown };

  beforeEach(() => {
    vi.useFakeTimers();
    FakeSocket.all = [];
    fetchCalls = [];
    fetchAnswer = () => ({ status: 500, body: null });
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.stubGlobal("location", { protocol: "http:", host: "example.test" });
    vi.stubGlobal("window", {
      setTimeout: (fn: () => void, ms: number) => setTimeout(fn, ms),
      clearTimeout: (id: number) => clearTimeout(id),
      setInterval: (fn: () => void, ms: number) => setInterval(fn, ms),
      clearInterval: (id: number) => clearInterval(id),
      addEventListener() {},
      removeEventListener() {},
    });
    vi.stubGlobal("document", { visibilityState: "visible", addEventListener() {}, removeEventListener() {} });
    vi.stubGlobal("fetch", async (url: string) => {
      fetchCalls.push(url);
      const { status, body } = fetchAnswer(url);
      return { ok: status < 400, status, text: async () => JSON.stringify(body) };
    });
    setDisplayZone("UTC");
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    setDisplayZone(null);
  });

  it("opens the socket again when the settings' zone differs from the one it was opened with", () => {
    const store = new LiveStore();
    store.start(() => {});
    const first = FakeSocket.all[0]!;
    expect(first.tz).toBe("UTC");
    first.open();
    first.receive({ t: "init", overview: overview("Europe/Berlin", "UTC") });
    // The figures cut at UTC midnight are never shown; a new socket asks for Berlin days.
    expect(store.getSnapshot().overview).toBeNull();
    expect(first.closedWith).toBe(1000);
    const second = FakeSocket.all[1]!;
    expect(second.tz).toBe("Europe/Berlin");
    second.open();
    second.receive({ t: "init", overview: overview("Europe/Berlin", "Europe/Berlin") });
    expect(FakeSocket.all).toHaveLength(2);
    expect(store.getSnapshot().link).toBe("live");
    expect(store.getSnapshot().overview?.tz).toBe("Europe/Berlin");

    // Another tab changes the zone: this one follows without showing the link as lost.
    second.receive({ t: "settings", settings: settings("Asia/Tokyo") });
    expect(displayZone()).toBe("Asia/Tokyo");
    expect(FakeSocket.all[2]!.tz).toBe("Asia/Tokyo");
    expect(store.getSnapshot().link).toBe("live");
    store.stop();
  });

  it("forgets commands that ended while the socket was down, then loads their final status", async () => {
    fetchAnswer = (url) => (url.startsWith("/api/commands")
      ? { status: 200, body: { items: [command("s", "completed")], total: 1, limit: 100, offset: 0 } }
      : { status: 500, body: null });
    const store = new LiveStore();
    store.start(() => {});
    const first = FakeSocket.all[0]!;
    first.open();
    first.receive({ t: "init", overview: overview("UTC", "UTC", [command("s", "executing")]) });
    expect(store.getSnapshot().commands.s!.status).toBe("executing");

    first.drop(1001); // the backend restarts and fails the command meanwhile
    await vi.advanceTimersByTimeAsync(2000);
    const second = FakeSocket.all[1]!;
    second.open();
    second.receive({ t: "init", overview: overview("UTC", "UTC", []) });
    expect(store.getSnapshot().commands.s).toBeUndefined();
    await vi.advanceTimersByTimeAsync(0);
    expect(fetchCalls.some((u) => u.startsWith("/api/commands?deviceId=dev"))).toBe(true);
    expect(store.getSnapshot().commands.s!.status).toBe("completed");
    store.stop();
  });

  it("asks whether the sign-in is still valid after connects keep closing before init", async () => {
    fetchAnswer = (url) => (url === "/api/auth/me"
      ? { status: 200, body: { setupNeeded: false, user: null, serverTime: 0 } }
      : { status: 500, body: null });
    const signedOut = vi.fn();
    const store = new LiveStore();
    store.start(signedOut);
    for (let i = 0; i < 2; i++) {
      FakeSocket.all[i]!.drop(1006);
      await vi.advanceTimersByTimeAsync(60_000);
    }
    expect(fetchCalls).toEqual([]);
    FakeSocket.all[2]!.drop(1006);
    await vi.advanceTimersByTimeAsync(0);
    expect(fetchCalls).toEqual(["/api/auth/me"]);
    expect(signedOut).toHaveBeenCalledTimes(1);
    expect(store.getSnapshot().link).toBe("signed_out");
  });

  it("keeps retrying when the sign-in is fine or the server cannot be reached", async () => {
    let answer: { status: number; body: unknown } = { status: 200, body: { setupNeeded: false, user: { username: "me" }, serverTime: 0 } };
    fetchAnswer = () => answer;
    const signedOut = vi.fn();
    const store = new LiveStore();
    store.start(signedOut);
    for (let i = 0; i < 3; i++) {
      FakeSocket.all[i]!.drop(1006);
      await vi.advanceTimersByTimeAsync(60_000);
    }
    expect(fetchCalls).toEqual(["/api/auth/me"]);
    answer = { status: 502, body: null };
    for (let i = 3; i < 6; i++) {
      FakeSocket.all[i]!.drop(1006);
      await vi.advanceTimersByTimeAsync(60_000);
    }
    expect(fetchCalls).toHaveLength(2);
    expect(signedOut).not.toHaveBeenCalled();
    expect(store.getSnapshot().link).toBe("connecting");
    store.stop();
  });

  it("counts only connects that never reached init", async () => {
    const store = new LiveStore();
    store.start(() => {});
    for (let i = 0; i < 6; i++) {
      const socket = FakeSocket.all[i]!;
      socket.open();
      socket.receive({ t: "init", overview: overview("UTC", "UTC") });
      socket.drop(1006);
      await vi.advanceTimersByTimeAsync(60_000);
    }
    expect(fetchCalls).toEqual([]);
    store.stop();
  });
});
