import { useCallback, useEffect, useState } from "react";
import { Search } from "lucide-react";
import { ACTIVITY_KINDS } from "@shared/api-types.ts";
import type { ActivityItem, ActivityLevel, ActivityResponse } from "@shared/api-types.ts";
import { api, apiUrl, errorText } from "../lib/api.ts";
import { live, useLive } from "../lib/live.ts";
import { Card, Empty, PageHeader } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { Input, Select } from "../ui/Fields.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { ACTIVITY_KIND_LABEL, ActivityList } from "../features/activity.tsx";
import { CsvLink } from "./Analytics.tsx";

export default function ActivityPage() {
  const snapshot = useLive();
  const device = snapshot.overview!.device;
  const [kind, setKind] = useState("");
  const [level, setLevel] = useState<"" | ActivityLevel>("");
  const [search, setSearch] = useState("");
  const [query, setQuery] = useState("");
  const [day, setDay] = useState("");
  const [items, setItems] = useState<ActivityItem[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const range = (() => {
    if (!day) return { from: undefined, to: undefined };
    const start = new Date(`${day}T00:00`);
    const end = new Date(start);
    end.setDate(end.getDate() + 1);
    return { from: start.getTime(), to: end.getTime() };
  })();
  const filters = { deviceId: device?.id, kinds: kind || undefined, level: level || undefined, q: query || undefined, from: range.from, to: range.to };

  const load = useCallback(async (before: string | null) => {
    if (!device) return;
    setLoading(true);
    setError(null);
    try {
      const res = await api.get<ActivityResponse>("/api/activity", { ...filters, limit: 100, before });
      setItems((old) => (before ? [...old, ...res.items.filter((i) => !old.some((o) => o.id === i.id))] : res.items));
      setNext(res.nextBefore);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setLoading(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [device?.id, kind, level, query, day]);

  useEffect(() => {
    void load(null);
  }, [load]);

  // New lines at the top, when they match the filters and no day in the past is chosen.
  useEffect(() => live.onMessage((m) => {
    if (m.t !== "activity" || m.deviceId !== device?.id || day) return;
    const fresh = m.items.filter((i) => (!kind || i.kind === kind) && (!level || i.level === level)
      && (!query || i.text.toLowerCase().includes(query.toLowerCase())));
    if (fresh.length) setItems((old) => [...fresh.filter((f) => !old.some((o) => o.id === f.id)), ...old].sort((a, b) => b.ts - a.ts));
  }), [device?.id, kind, level, query, day]);

  return (
    <div>
      <PageHeader title="Activity Logs" hint="Everything the mod and the server recorded, newest first."
        actions={<CsvLink href={apiUrl("/api/export/activity.csv", { ...filters })} label="CSV" />} />
      <Card flush>
        <div className="flex flex-wrap items-center gap-2 border-b border-line px-3 py-2">
          <form className="relative min-w-[180px] flex-1" onSubmit={(e) => { e.preventDefault(); setQuery(search.trim()); }}>
            <Search size={15} className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-fg-3" />
            <Input aria-label="Search the activity" placeholder="Search…" className="h-8 pl-8 text-[13px]" value={search}
              onChange={(e) => { setSearch(e.target.value); if (e.target.value === "") setQuery(""); }} />
          </form>
          <Select aria-label="Kind" className="h-8 w-auto text-[13px]" value={kind} onChange={(e) => setKind(e.target.value)}>
            <option value="">All events</option>
            {ACTIVITY_KINDS.map((k) => <option key={k} value={k}>{ACTIVITY_KIND_LABEL[k] ?? k}</option>)}
          </Select>
          <Select aria-label="Level" className="h-8 w-auto text-[13px]" value={level} onChange={(e) => setLevel(e.target.value as "" | ActivityLevel)}>
            <option value="">All levels</option>
            <option value="info">Info</option>
            <option value="warn">Warnings</option>
            <option value="error">Errors</option>
          </Select>
          <Input type="date" aria-label="Day" className="h-8 w-auto text-[13px]" value={day} onChange={(e) => setDay(e.target.value)} />
          {(kind || level || query || day) && <Button size="sm" variant="ghost" onClick={() => { setKind(""); setLevel(""); setSearch(""); setQuery(""); setDay(""); }}>Clear</Button>}
        </div>
        {error ? <Empty title="Could not load the activity">{error}</Empty>
          : items.length === 0 && loading ? <div className="flex h-40 items-center justify-center text-fg-3"><Spinner /></div>
          : items.length === 0 ? <Empty title="Nothing here">No activity matches.</Empty>
          : <div className="px-4"><ActivityList items={items} showDate /></div>}
        {next && (
          <div className="flex justify-center border-t border-line py-3"><Button busy={loading} onClick={() => void load(next)}>Load older</Button></div>
        )}
      </Card>
    </div>
  );
}
