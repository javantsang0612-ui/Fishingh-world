import { useMemo, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { ArrowDown, ArrowLeft, ArrowUp, Trophy } from "lucide-react";
import type { FishingSession, SessionDetailResponse, SessionsResponse } from "@shared/api-types.ts";
import { api, apiUrl } from "../lib/api.ts";
import { useLive } from "../lib/live.ts";
import { useApi } from "../lib/useApi.ts";
import { combinedValue, perHour, toNumber } from "../lib/decimal.ts";
import {
  displayZone, formatAmount, formatCount, formatDuration, formatExact, formatFull, formatMoney,
} from "../lib/format.ts";
import { cn } from "../lib/cn.ts";
import { Card, Empty, PageHeader, Row, Stat } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { StatusPill } from "../ui/StatusPill.tsx";
import type { Tone } from "../ui/StatusPill.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { ChartCard } from "../charts/ChartCard.tsx";
import { TimeChart } from "../charts/TimeChart.tsx";
import { SERIES } from "../charts/theme.ts";
import { RANGE_MS, RangePicker } from "../features/range.tsx";
import type { Range } from "../features/range.tsx";
import { hasRate, plotEarnings } from "../features/earnings.ts";
import { CsvLink } from "./Analytics.tsx";

const PAGE = 25;
const STATUS: Record<FishingSession["status"], { label: string; tone: Tone }> = {
  open: { label: "Running", tone: "good" },
  ended: { label: "Ended", tone: "neutral" },
  interrupted: { label: "Cut short", tone: "warning" },
};

type SortKey = "startedAt" | "durationSec" | "money" | "tokens" | "combined" | "combinedPerHour" | "moneyPerHour" | "fish" | "sold";

export default function SessionsPage() {
  const { id } = useParams();
  return id ? <SessionDetail id={id} /> : <SessionList />;
}

function SessionList() {
  const snapshot = useLive();
  const device = snapshot.overview!.device;
  const rate = snapshot.overview!.settings.tokenRate;
  const showCombined = hasRate(rate);
  const navigate = useNavigate();
  const [range, setRange] = useState<Range>({ key: "all" });
  const [sort, setSort] = useState<SortKey>("startedAt");
  const [order, setOrder] = useState<"asc" | "desc">("desc");
  const [offset, setOffset] = useState(0);
  const [compare, setCompare] = useState<FishingSession[]>([]);

  const bounds = useMemo(() => {
    const now = Date.now() + snapshot.clockOffset;
    if (range.key === "custom") return { from: range.from, to: range.to };
    if (range.key === "all" || range.key === "session") return { from: undefined, to: undefined };
    return { from: now - RANGE_MS[range.key]!, to: undefined };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [range]);
  const list = useApi<SessionsResponse>(device ? `${device.id}:${sort}:${order}:${offset}:${bounds.from}:${bounds.to}` : null, (signal) =>
    api.get<SessionsResponse>("/api/sessions", { deviceId: device!.id, sort, order, limit: PAGE, offset, from: bounds.from, to: bounds.to }, signal));
  // The most profitable session over the same filter, for the highlight.
  const best = useApi<SessionsResponse>(device ? `${device.id}:best:${bounds.from}:${bounds.to}:${rate}` : null, (signal) =>
    api.get<SessionsResponse>("/api/sessions", { deviceId: device!.id, sort: showCombined ? "combinedPerHour" : "moneyPerHour", order: "desc", limit: 1, from: bounds.from, to: bounds.to }, signal));
  const bestId = best.data?.items[0]?.id;

  if (!device) return <><PageHeader title="Session History" /><Card><Empty title="No game paired yet" /></Card></>;

  const setSorting = (key: SortKey) => {
    if (key === sort) setOrder(order === "desc" ? "asc" : "desc");
    else {
      setSort(key);
      setOrder("desc");
    }
    setOffset(0);
  };
  const toggleCompare = (s: FishingSession) => {
    setCompare((old) => (old.some((o) => o.id === s.id) ? old.filter((o) => o.id !== s.id) : [...old, s].slice(-4)));
  };

  const head = (key: SortKey | null, label: string, right = true) => (
    <th className={cn("whitespace-nowrap border-b border-line px-3 py-2 font-medium", right && "text-right")}>
      {key ? (
        <button type="button" onClick={() => setSorting(key)} className={cn("inline-flex items-center gap-1 hover:text-fg", sort === key && "text-fg")}>
          {label}{sort === key && (order === "desc" ? <ArrowDown size={12} /> : <ArrowUp size={12} />)}
        </button>
      ) : label}
    </th>
  );

  return (
    <div>
      <PageHeader title="Session History" hint="A session starts when fishing starts. Sessions cut short by a crash or disconnect are kept."
        actions={
          <>
            <RangePicker value={range} onChange={(r) => { setRange(r); setOffset(0); }} allowSession={false} />
            <CsvLink href={apiUrl("/api/export/sessions.csv", { deviceId: device.id, from: bounds.from, to: bounds.to })} label="CSV" />
          </>
        } />

      {best.data?.items[0] && (
        <button type="button" onClick={() => navigate(`/sessions/${best.data!.items[0]!.id}`)}
          className="mb-3 flex w-full items-center gap-3 rounded-lg border border-line bg-card px-4 py-3 text-left hover:bg-raised">
          <Trophy size={18} className="shrink-0 text-warning" />
          <span className="min-w-0 flex-1 text-[13px] text-fg-2">
            <span className="font-medium text-fg">Most profitable</span> (per hour{showCombined ? ", money + tokens" : ""}): {formatFull(best.data.items[0].startedAt)} ·{" "}
            {formatDuration(best.data.items[0].durationSec)} ·{" "}
            <span className="num text-fg">{formatMoney(showCombined ? perHour(combinedValue(best.data.items[0].money, best.data.items[0].tokens, rate), best.data.items[0].durationSec) : best.data.items[0].moneyPerHour)}/h</span>
          </span>
        </button>
      )}

      {compare.length > 0 && <CompareTable sessions={compare} rate={rate} onClear={() => setCompare([])} onRemove={toggleCompare} />}

      <Card flush>
        {list.error ? <Empty title="Could not load the sessions">{list.error}</Empty>
          : !list.data ? <div className="flex h-40 items-center justify-center text-fg-3"><Spinner /></div>
          : list.data.items.length === 0 ? <Empty title="No sessions in this range">Sessions appear once the mod has started fishing.</Empty>
          : (
            <div className="overflow-x-auto">
              <table className="w-full min-w-[860px] border-collapse text-[13px]">
                <thead>
                  <tr className="text-left text-xs text-fg-3">
                    <th className="w-10 border-b border-line py-2 pl-4"><span className="sr-only">Compare</span></th>
                    {head("startedAt", "Started", false)}
                    {head(null, "Status", false)}
                    {head("durationSec", "Duration")}
                    {head("money", "Money")}
                    {head("tokens", "Tokens")}
                    {showCombined && head("combined", "Combined")}
                    {head(showCombined ? "combinedPerHour" : "moneyPerHour", "Per hour")}
                    {head("fish", "Fish")}
                    {head("sold", "Sold")}
                    {head(null, "Ended because", false)}
                  </tr>
                </thead>
                <tbody>
                  {list.data.items.map((s) => {
                    const checked = compare.some((c) => c.id === s.id);
                    return (
                      <tr key={s.id} className={cn("cursor-pointer hover:bg-raised", s.id === bestId && "bg-accent-soft/40")} onClick={() => navigate(`/sessions/${s.id}`)}>
                        <td className="border-b border-line/60 py-2 pl-4" onClick={(e) => e.stopPropagation()}>
                          <input type="checkbox" checked={checked} onChange={() => toggleCompare(s)} aria-label="Compare this session"
                            className="size-4 accent-[var(--color-accent)]" />
                        </td>
                        <td className="num whitespace-nowrap border-b border-line/60 px-3 py-2 text-fg">{formatFull(s.startedAt)}</td>
                        <td className="border-b border-line/60 px-3 py-2"><StatusPill tone={STATUS[s.status].tone} live={s.status === "open"}>{STATUS[s.status].label}</StatusPill></td>
                        <td className="num border-b border-line/60 px-3 py-2 text-right">{formatDuration(s.durationSec)}</td>
                        <td className="num border-b border-line/60 px-3 py-2 text-right" title={formatExact(s.money)}>{formatMoney(s.money)}</td>
                        <td className="num border-b border-line/60 px-3 py-2 text-right" title={formatExact(s.tokens)}>{formatAmount(s.tokens)}</td>
                        {showCombined && <td className="num border-b border-line/60 px-3 py-2 text-right">{formatMoney(combinedValue(s.money, s.tokens, rate))}</td>}
                        <td className="num border-b border-line/60 px-3 py-2 text-right">
                          {s.durationSec > 0 ? formatMoney(showCombined ? perHour(combinedValue(s.money, s.tokens, rate), s.durationSec) : s.moneyPerHour) : "–"}
                        </td>
                        <td className="num border-b border-line/60 px-3 py-2 text-right">{formatCount(s.fish)}</td>
                        <td className="num border-b border-line/60 px-3 py-2 text-right">{formatCount(s.sold)}</td>
                        <td className="max-w-[200px] truncate border-b border-line/60 px-3 py-2 text-fg-2" title={s.endReason ?? undefined}>{s.endReason ?? (s.status === "open" ? "–" : "Unknown")}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        {list.data && list.data.total > PAGE && (
          <div className="flex items-center justify-between border-t border-line px-4 py-2 text-xs text-fg-2">
            <span>{offset + 1}–{Math.min(offset + PAGE, list.data.total)} of {list.data.total}</span>
            <div className="flex gap-2">
              <Button size="sm" disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - PAGE))}>Previous</Button>
              <Button size="sm" disabled={offset + PAGE >= list.data.total} onClick={() => setOffset(offset + PAGE)}>Next</Button>
            </div>
          </div>
        )}
      </Card>
      {compare.length === 0 && list.data && list.data.items.length > 1 && (
        <p className="mt-2 text-xs text-fg-3">Tick up to four sessions to compare them side by side.</p>
      )}
    </div>
  );
}

function CompareTable({ sessions, rate, onClear, onRemove }: { sessions: FishingSession[]; rate: string; onClear: () => void; onRemove: (s: FishingSession) => void }) {
  const showCombined = hasRate(rate);
  const rows: Array<[string, (s: FishingSession) => string, (s: FishingSession) => number]> = [
    ["Started", (s) => formatFull(s.startedAt), (s) => -s.startedAt],
    ["Duration", (s) => formatDuration(s.durationSec), (s) => s.durationSec],
    ["Active / idle", (s) => `${formatDuration(s.activeSec)} / ${formatDuration(s.idleSec)}`, (s) => s.activeSec],
    ["Money", (s) => formatMoney(s.money), (s) => toNumber(s.money)],
    ["Tokens", (s) => formatAmount(s.tokens), (s) => toNumber(s.tokens)],
    ...(showCombined ? [["Combined", (s: FishingSession) => formatMoney(combinedValue(s.money, s.tokens, rate)), (s: FishingSession) => toNumber(combinedValue(s.money, s.tokens, rate))] as [string, (s: FishingSession) => string, (s: FishingSession) => number]] : []),
    ["Money per hour", (s) => (s.moneyPerHour ? formatMoney(s.moneyPerHour) : "–"), (s) => toNumber(s.moneyPerHour)],
    ["Tokens per hour", (s) => (s.tokensPerHour ? formatAmount(s.tokensPerHour) : "–"), (s) => toNumber(s.tokensPerHour)],
    ["Fish / sold", (s) => `${formatCount(s.fish)} / ${formatCount(s.sold)}`, (s) => s.fish],
    ["Fish per hour", (s) => (s.fishPerHour ? formatAmount(s.fishPerHour) : "–"), (s) => toNumber(s.fishPerHour)],
    ["Island switches", (s) => formatCount(s.islandSwitches), () => 0],
  ];
  return (
    <Card title="Comparison" className="mb-3" flush actions={<Button size="sm" variant="ghost" onClick={onClear}>Clear</Button>}>
      <div className="overflow-x-auto">
        <table className="w-full border-collapse text-[13px]">
          <thead>
            <tr className="text-xs text-fg-3">
              <th className="border-b border-line px-4 py-2 text-left font-medium" />
              {sessions.map((s, i) => (
                <th key={s.id} className="border-b border-line px-3 py-2 text-right font-medium">
                  <button type="button" onClick={() => onRemove(s)} className="hover:text-fg" title="Remove from the comparison">Session {i + 1} ×</button>
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {rows.map(([label, show, score]) => {
              const top = Math.max(...sessions.map(score));
              return (
                <tr key={label}>
                  <td className="border-b border-line/60 px-4 py-2 text-fg-2">{label}</td>
                  {sessions.map((s) => (
                    <td key={s.id} className={cn("num border-b border-line/60 px-3 py-2 text-right", sessions.length > 1 && label !== "Started" && label !== "Island switches" && score(s) === top && top > 0 ? "font-semibold text-accent" : "text-fg")}>
                      {show(s)}
                    </td>
                  ))}
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </Card>
  );
}

function SessionDetail({ id }: { id: string }) {
  const snapshot = useLive();
  const device = snapshot.overview!.device;
  const rate = snapshot.overview!.settings.tokenRate;
  const showCombined = hasRate(rate);
  const [nonce, setNonce] = useState(0);
  const detail = useApi<SessionDetailResponse>(device ? `${id}:${nonce}` : null, (signal) =>
    api.get<SessionDetailResponse>(`/api/sessions/${encodeURIComponent(id)}`, { deviceId: device!.id, tz: displayZone() }, signal));
  const s = detail.data?.session;
  const points = detail.data?.series.points ?? [];
  const data = plotEarnings(points, rate, true);
  const series = [{ key: "money", label: "Money", color: SERIES.money }, ...(showCombined ? [{ key: "combined", label: "Combined", color: SERIES.combined }] : [])];
  return (
    <div>
      <div className="mb-3">
        <Link to="/sessions" className="inline-flex items-center gap-1.5 text-[13px] text-fg-2 hover:text-fg"><ArrowLeft size={15} /> All sessions</Link>
      </div>
      {detail.error ? <Card><Empty title="Could not load this session">{detail.error}</Empty></Card>
        : !s ? <div className="flex h-60 items-center justify-center text-fg-3"><Spinner /></div>
        : (
          <>
            <PageHeader title={`Session of ${formatFull(s.startedAt)}`}
              hint={s.endedAt ? `Ended ${formatFull(s.endedAt)}${s.endReason ? ` · ${s.endReason}` : ""}` : s.status === "open" ? "Still running" : "Cut short without an end (crash or disconnect)"}
              actions={<><StatusPill tone={STATUS[s.status].tone} live={s.status === "open"}>{STATUS[s.status].label}</StatusPill>
                {s.status === "open" && <Button size="sm" onClick={() => setNonce((n) => n + 1)}>Refresh</Button>}</>} />
            <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
              <Stat label="Money" value={<span title={formatExact(s.money)}>{formatMoney(s.money)}</span>} sub={s.moneyPerHour ? `${formatMoney(s.moneyPerHour)} per hour` : undefined} />
              <Stat label="Tokens" value={<span title={formatExact(s.tokens)}>{formatAmount(s.tokens)}</span>} sub={s.tokensPerHour ? `${formatAmount(s.tokensPerHour)} per hour` : undefined} />
              <Stat label="Combined" value={showCombined ? formatMoney(combinedValue(s.money, s.tokens, rate)) : "–"} sub={showCombined ? `1 token = ${formatMoney(rate)}` : "Set a token value in Settings"} />
              <Stat label="Duration" value={formatDuration(s.durationSec)} sub={`${formatDuration(s.activeSec)} active · ${formatDuration(s.idleSec)} idle`} />
            </div>
            <div className="mt-3 grid gap-3 xl:grid-cols-3">
              <ChartCard className="xl:col-span-2" title="Earnings during the session" hint="Running total" data={data} series={series}
                formatCell={(v) => formatExact(v)} emptyText="No samples were recorded in this session.">
                <TimeChart data={data} series={series} kind={showCombined ? "line" : "area"} height={280} formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)} />
              </ChartCard>
              <Card title="Figures">
                <dl className="divide-y divide-line">
                  <Row label="Fish caught">{formatCount(s.fish)}</Row>
                  <Row label="Items sold">{formatCount(s.sold)}</Row>
                  <Row label="Fish per hour">{s.fishPerHour ? formatAmount(s.fishPerHour) : "–"}</Row>
                  <Row label="Island switches">{formatCount(s.islandSwitches)}</Row>
                  <Row label="Last report">{formatFull(s.updatedAt)}</Row>
                  <Row label="Why it ended">{s.endReason ?? "–"}</Row>
                </dl>
              </Card>
            </div>
          </>
        )}
    </div>
  );
}
