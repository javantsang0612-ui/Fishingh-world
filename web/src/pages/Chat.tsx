import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { FormEvent } from "react";
import { ArrowDown, Search, Send, Terminal } from "lucide-react";
import type { ChatItem, ChatKind, ChatResponse } from "@shared/api-types.ts";
import { api, ApiError, errorText } from "../lib/api.ts";
import { live, useLive } from "../lib/live.ts";
import { formatDate, formatFull, formatTime } from "../lib/format.ts";
import { cn } from "../lib/cn.ts";
import { Card, Empty, PageHeader } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { Input } from "../ui/Fields.tsx";
import { ConfirmDialog } from "../ui/Dialog.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { useToast } from "../ui/Toast.tsx";
import { CommandLine, useRemote } from "../features/commands.tsx";
import { ChatText, chatCursor, compareChat, mergeChat } from "../features/chatText.tsx";

const KINDS: Array<{ kind: ChatKind; label: string }> = [
  { kind: "player", label: "Players" }, { kind: "system", label: "Server" }, { kind: "mod", label: "Mod" },
];
const MAX_LEN = 256;
/** Lines per request. */
const PAGE = 100;
/** Pages fetched to fill in what was missed during a reconnect; past that, the list starts again from the newest. */
const REFILL_PAGES = 20;

export default function ChatPage() {
  const snapshot = useLive();
  const device = snapshot.overview!.device;
  const settings = snapshot.overview!.settings;
  const { canSend, commands, send, sending } = useRemote();
  const toast = useToast();
  const [items, setItems] = useState<ChatItem[]>([]);
  const [older, setOlder] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [search, setSearch] = useState("");
  const [query, setQuery] = useState("");
  const [kinds, setKinds] = useState<ChatKind[]>(["player", "system", "mod"]);
  const [atBottom, setAtBottom] = useState(true);
  const [unseen, setUnseen] = useState(0);
  const [message, setMessage] = useState("");
  const [command, setCommand] = useState("");
  const [confirm, setConfirm] = useState<string | null>(null);
  const scroller = useRef<HTMLDivElement>(null);
  const keepScroll = useRef<number | null>(null);
  const filtered = query !== "" || kinds.length < 3;

  const fetchPage = useCallback(async (params: Record<string, string | undefined>) => {
    return api.get<ChatResponse>("/api/chat", { deviceId: device?.id, limit: PAGE, q: query || undefined, kind: kinds.length < 3 ? kinds : undefined, ...params });
  }, [device?.id, query, kinds]);

  // First page (the newest 100), again whenever the filters change.
  useEffect(() => {
    if (!device) return;
    let cancelled = false;
    setLoading(true);
    setError(null);
    fetchPage({}).then(
      (res) => {
        if (cancelled) return;
        setItems([...res.items].reverse());
        setOlder(res.nextBefore);
        setLoading(false);
        setUnseen(0);
        requestAnimationFrame(() => scroller.current?.scrollTo({ top: scroller.current.scrollHeight }));
      },
      (e) => {
        if (cancelled) return;
        setError(errorText(e));
        setLoading(false);
      },
    );
    return () => {
      cancelled = true;
    };
  }, [device, fetchPage]);

  // Live lines; after a reconnect, every line missed meanwhile is fetched, page by page (never anything re-sent).
  const itemsRef = useRef(items);
  itemsRef.current = items;
  useEffect(() => {
    let active = true;
    const refill = async (last: ChatItem) => {
      const missed: ChatItem[] = [];
      let after = chatCursor(last);
      for (let page = 0; page < REFILL_PAGES; page++) {
        const res = await fetchPage({ after });
        if (!active) return;
        missed.push(...res.items);
        if (res.items.length < PAGE || !res.nextAfter) {
          setItems((old) => mergeChat(old, missed));
          return;
        }
        after = res.nextAfter;
      }
      // Too much was missed to fill in: start again from the newest lines, as on opening the
      // page ("Load older" reaches the rest), keeping live lines that came in meanwhile.
      const res = await fetchPage({});
      if (!active) return;
      const newest = res.items[0];
      setItems((old) => mergeChat([...res.items].reverse(), newest ? old.filter((i) => compareChat(i, newest) > 0) : old));
      setOlder(res.nextBefore);
    };
    const unsubscribe = live.onMessage((m) => {
      if (m.t === "chat" && m.deviceId === device?.id) {
        const shown = m.items.filter((i) => kinds.includes(i.kind) && (!query || i.text.toLowerCase().includes(query.toLowerCase())));
        if (shown.length === 0) return;
        setItems((old) => mergeChat(old, shown));
        if (!atBottomRef.current) setUnseen((n) => n + shown.length);
      } else if (m.t === "init") {
        const last = itemsRef.current[itemsRef.current.length - 1];
        if (last) void refill(last).catch(() => undefined);
      }
    });
    return () => {
      active = false;
      unsubscribe();
    };
  }, [device?.id, kinds, query, fetchPage]);

  const atBottomRef = useRef(true);
  const onScroll = () => {
    const el = scroller.current;
    if (!el) return;
    const bottom = el.scrollHeight - el.scrollTop - el.clientHeight < 40;
    atBottomRef.current = bottom;
    setAtBottom(bottom);
    if (bottom) setUnseen(0);
  };

  // Stay at the bottom as lines arrive, unless the reader scrolled up; keep the place when older lines load.
  useLayoutEffect(() => {
    const el = scroller.current;
    if (!el) return;
    if (keepScroll.current !== null) {
      el.scrollTop = el.scrollHeight - keepScroll.current;
      keepScroll.current = null;
    } else if (atBottomRef.current) {
      el.scrollTop = el.scrollHeight;
    }
  }, [items]);

  const loadOlder = async () => {
    if (!older) return;
    setLoading(true);
    try {
      const res = await fetchPage({ before: older });
      keepScroll.current = (scroller.current?.scrollHeight ?? 0) - (scroller.current?.scrollTop ?? 0);
      setItems((old) => {
        const known = new Set(old.map((o) => o.id));
        return [...[...res.items].reverse().filter((i) => !known.has(i.id)), ...old];
      });
      setOlder(res.nextBefore);
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setLoading(false);
    }
  };

  const sendChat = async (event: FormEvent) => {
    event.preventDefault();
    const text = message.trim();
    if (!text) return;
    const sent = await send("chat", { text });
    if (sent) setMessage("");
  };

  const sendCommand = async (event: FormEvent | null, confirmed = false) => {
    event?.preventDefault();
    const text = command.trim().replace(/^\/+/, "");
    if (!text) return;
    try {
      const sent = await send("command", { text }, confirmed);
      if (sent) setCommand("");
    } catch (e) {
      if (e instanceof ApiError && e.needsConfirmation) setConfirm(text);
      else toast.error(errorText(e));
    }
  };

  const mySends = useMemo(() => commands.filter((c) => c.type === "chat" || c.type === "command").slice(0, 3), [commands]);
  const allowedHint = settings.allowAnyCommand ? "Any command is allowed (set in Settings)." : `Allowed: ${settings.allowedCommands.map((c) => "/" + c).join(", ") || "none (change in Settings)"}`;

  return (
    <div className="flex flex-col lg:h-[calc(100dvh-3rem)]">
      <PageHeader title="Live Chat" hint={settings.forwardChat ? "What the game sees in chat, as it arrives." : "Chat forwarding is off in Settings: no new lines arrive."} />
      <Card flush className="flex min-h-[60dvh] flex-1 flex-col lg:min-h-0" bodyClassName="flex min-h-0 flex-1 flex-col">
        <div className="flex flex-wrap items-center gap-2 border-b border-line px-3 py-2">
          <form className="relative min-w-[180px] flex-1" onSubmit={(e) => { e.preventDefault(); setQuery(search.trim()); }}>
            <Search size={15} className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-fg-3" />
            <Input aria-label="Search the chat" placeholder="Search…" className="h-8 pl-8 text-[13px]" value={search}
              onChange={(e) => { setSearch(e.target.value); if (e.target.value === "") setQuery(""); }} />
          </form>
          <div className="flex gap-1" role="group" aria-label="Show">
            {KINDS.map(({ kind, label }) => {
              const on = kinds.includes(kind);
              return (
                <button key={kind} type="button" aria-pressed={on}
                  onClick={() => setKinds((old) => (on ? (old.length > 1 ? old.filter((k) => k !== kind) : old) : [...old, kind]))}
                  className={cn("h-8 rounded-md border px-2.5 text-xs font-medium", on ? "border-line-strong bg-hover text-fg" : "border-line text-fg-3 hover:text-fg-2")}>
                  {label}
                </button>
              );
            })}
          </div>
        </div>

        <div className="relative min-h-0 flex-1">
          <div ref={scroller} onScroll={onScroll} className="absolute inset-0 overflow-y-auto px-3 py-2 font-mono text-[13px] leading-5" role="log" aria-live="polite">
            {older && (
              <div className="mb-2 flex justify-center"><Button size="sm" variant="ghost" busy={loading} onClick={() => void loadOlder()}>Load older</Button></div>
            )}
            {error ? <Empty title="Could not load the chat">{error}</Empty>
              : loading && items.length === 0 ? <div className="flex h-40 items-center justify-center text-fg-3"><Spinner /></div>
              : items.length === 0 ? <Empty title={filtered ? "Nothing matches" : "No chat yet"}>{filtered ? "Change the search or the filters." : "Lines appear here as the game receives them."}</Empty>
              : items.map((item, i) => {
                  const prev = items[i - 1];
                  const newDay = !prev || formatDate(prev.ts) !== formatDate(item.ts);
                  return (
                    <div key={item.id}>
                      {newDay && <div className="my-2 text-center font-sans text-[11px] font-medium uppercase tracking-wide text-fg-3">{formatDate(item.ts)}</div>}
                      <div className={cn("flex gap-2 rounded-sm px-1 py-px hover:bg-raised", item.kind === "mod" && "text-accent")}>
                        <time className="num shrink-0 text-fg-3" title={formatFull(item.ts)}>{formatTime(item.ts, true)}</time>
                        <span className={cn("shrink-0 rounded-sm px-1 font-sans text-[10px] font-semibold uppercase leading-5",
                          item.kind === "player" ? "text-info" : item.kind === "system" ? "text-fg-3" : "text-accent")}>
                          {item.kind === "player" ? "chat" : item.kind === "system" ? "server" : "mod"}
                        </span>
                        <span className="min-w-0 whitespace-pre-wrap break-words text-fg"><ChatText item={item} /></span>
                      </div>
                    </div>
                  );
                })}
          </div>
          {!atBottom && (
            <button type="button" onClick={() => scroller.current?.scrollTo({ top: scroller.current.scrollHeight, behavior: "smooth" })}
              className="absolute bottom-3 right-3 inline-flex h-8 items-center gap-1.5 rounded-full border border-line-strong bg-raised px-3 text-xs text-fg shadow-lg">
              <ArrowDown size={14} /> {unseen > 0 ? `${unseen} new` : "Latest"}
            </button>
          )}
        </div>

        <div className="space-y-2 border-t border-line p-3">
          {mySends.length > 0 && <div className="space-y-1.5">{mySends.map((c) => <CommandLine key={c.id} command={c} />)}</div>}
          <form onSubmit={sendChat} className="flex gap-2">
            <Input aria-label="Chat message" placeholder={canSend ? "Message to the server chat…" : "The game is not connected"} maxLength={MAX_LEN}
              value={message} disabled={!canSend} onChange={(e) => setMessage(e.target.value)} />
            <Button type="submit" variant="primary" icon={<Send size={15} />} busy={sending.chat} disabled={!canSend || !message.trim()}>Send</Button>
          </form>
          <form onSubmit={(e) => void sendCommand(e)} className="flex gap-2">
            <div className="relative flex-1">
              <span className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 font-mono text-sm text-fg-3">/</span>
              <Input aria-label="Server command" placeholder={canSend ? "command" : "The game is not connected"} maxLength={MAX_LEN}
                className="pl-6 font-mono" value={command} disabled={!canSend} onChange={(e) => setCommand(e.target.value)} />
            </div>
            <Button type="submit" icon={<Terminal size={15} />} busy={sending.command} disabled={!canSend || !command.trim().replace(/^\/+/, "")}>Run</Button>
          </form>
          <p className="text-xs text-fg-3">{allowedHint} Up to {MAX_LEN} characters. Nothing is sent again by itself after a reconnect.</p>
        </div>
      </Card>
      <ConfirmDialog open={confirm !== null} onClose={() => setConfirm(null)} title="Run this command?" confirmLabel="Run it" danger
        onConfirm={() => { setConfirm(null); void sendCommand(null, true); }}>
        <code className="font-mono text-fg">/{confirm}</code> is on the list of commands that need a confirmation (it may cost money or items, or be hard to undo).
      </ConfirmDialog>
    </div>
  );
}
