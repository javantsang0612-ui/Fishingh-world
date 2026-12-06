import type { ChatItem, ChatSpan } from "@shared/api-types.ts";

/**
 * Minecraft's colours are made for a dark, see-through background, so they read on this page as
 * they do in the game. Only the very dark ones are lifted a little to stay legible on near-black.
 */
const LIFT: Record<string, string> = {
  "#000000": "#8a8f94", "#0000aa": "#5c6cff", "#000080": "#5c6cff", "#aa0000": "#e04545", "#00aa00": "#3fbf3f", "#00aaaa": "#2fc0c0", "#aa00aa": "#c44fc4",
};

function spanStyle(span: ChatSpan): React.CSSProperties {
  const color = span.color ? LIFT[span.color.toLowerCase()] ?? span.color : undefined;
  const decorations = [span.underlined && "underline", span.strikethrough && "line-through"].filter(Boolean).join(" ");
  return {
    color,
    fontWeight: span.bold ? 600 : undefined,
    fontStyle: span.italic ? "italic" : undefined,
    textDecoration: decorations || undefined,
  };
}

/** A chat line with its colours and styles; obfuscated text is shown blurred, not scrambled. */
export function ChatText({ item }: { item: ChatItem }) {
  if (!item.spans || item.spans.length === 0) return <>{item.text}</>;
  return (
    <>
      {item.spans.map((span, i) => (
        <span key={i} style={spanStyle(span)} className={span.obfuscated ? "blur-[3px]" : undefined}>{span.text}</span>
      ))}
    </>
  );
}

/** The cursor for a chat item, as the backend writes it. */
export function chatCursor(item: ChatItem): string {
  return `${item.ts}_${item.id}`;
}

/** The backend's order of chat lines: by time, then by id (a growing number). */
export function compareChat(a: ChatItem, b: ChatItem): number {
  if (a.ts !== b.ts) return a.ts - b.ts;
  if (/^\d+$/.test(a.id) && /^\d+$/.test(b.id) && a.id.length !== b.id.length) return a.id.length - b.id.length;
  return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
}

/** Lines merged into a list, without repeats and in the backend's order, keeping the newest `keep`. */
export function mergeChat(old: ChatItem[], added: ChatItem[], keep = 2000): ChatItem[] {
  const known = new Set(old.map((o) => o.id));
  const fresh = added.filter((i) => !known.has(i.id) && (known.add(i.id), true));
  if (fresh.length === 0) return old;
  return [...old, ...fresh].sort(compareChat).slice(-keep);
}
