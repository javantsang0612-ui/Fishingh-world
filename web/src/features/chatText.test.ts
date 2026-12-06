import { describe, expect, it } from "vitest";
import type { ChatItem } from "@shared/api-types.ts";
import { compareChat, mergeChat } from "./chatText.tsx";

const line = (id: string, ts: number): ChatItem => ({ id, deviceId: "d", ts, kind: "player", sender: null, text: id, spans: null });

describe("chat merge", () => {
  it("orders by time, then by numeric id", () => {
    expect([line("10", 5), line("9", 5), line("1", 7), line("2", 1)].sort(compareChat).map((l) => l.id)).toEqual(["2", "9", "10", "1"]);
  });
  it("puts refilled lines before live lines that arrived first, without repeats", () => {
    const shown = [line("1", 1), line("2", 2), line("50", 50)]; // 50 came live before the refill
    const refill = [line("3", 3), line("4", 4), line("50", 50)];
    expect(mergeChat(shown, refill).map((l) => l.id)).toEqual(["1", "2", "3", "4", "50"]);
  });
  it("keeps the newest lines and returns the same list when nothing is new", () => {
    const shown = [line("1", 1), line("2", 2)];
    expect(mergeChat(shown, [line("2", 2)])).toBe(shown);
    expect(mergeChat(shown, [line("3", 3)], 2).map((l) => l.id)).toEqual(["2", "3"]);
  });
});
