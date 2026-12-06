import { useMemo, useState } from "react";
import { Download } from "lucide-react";
import type { PeriodsResponse, SeriesPoint, SeriesResponse, SessionDetailResponse, SummaryResponse } from "@shared/api-types.ts";
import { api, apiUrl } from "../lib/api.ts";
import { useLive } from "../lib/live.ts";
import { useApi } from "../lib/useApi.ts";
import { combinedValue } from "../lib/decimal.ts";
import {
  displayZone, formatAmount, formatCount, formatDate, formatDayTime, formatDuration, formatExact, formatMoney, formatPercent,
} from "../lib/format.ts";
import { Card, Empty, PageHeader, Row, Stat } from "../ui/Card.tsx";
import { Segmented } from "../ui/Fields.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { ChartCard } from "../charts/ChartCard.tsx";
import { TimeChart } from "../charts/TimeChart.tsx";
import type { TimePoint } from "../charts/TimeChart.tsx";
import { SERIES } from "../charts/theme.ts";
import { RANGE_MS, RangePicker } from "../features/range.tsx";
import type { Range } from "../features/range.tsx";
import { hasRate, plotEarnings, ratePoints } from "../features/earnings.ts";

const BUCKET_MS: Record<string, number> = { minute: 60_000, "5min": 300_000, "15min": 900_000, hour: 3_600_000, day: 86_400_000, week: 604_800_000, month: 2_592_000_000 };
/** Minutes for a time axis: seconds under a minute, one decimal under ten, so ticks stay distinct. */
function formatMinutes(v: number): string {
  if (v <= 0) return "0m";
  if (v < 1) return `${Math.round(v * 60)}s`;
  if (v < 10) return `${Number(v.toFixed(1))}m`;
  return `${Math.round(v)}m`;
}

const BUCKET_WORD: Record<string, string> = { minute: "minute", "5min": "5 minutes", "15min": "15 minutes", hour: "hour", day: "day", week: "week", month: "month" };

export default function AnalyticsPage() {
  const snapshot = useLive();
  const overview = snapshot.overview!;
  const device = overview.device;
  const session = overview.state?.session ?? null;
  const rate = overview.settings.tokenRate;
  const [range, setRange] = useState<Range>({ key: "24h" });
  const [stamp] = useState(() => Date.now() + snapshot.clockOffset);

  // The range as times. "All" (from 0) is sent as from=first: the backend starts at the first sample.
  const bounds = useMemo(() => {
    const now = Date.now() + snapshot.clockOffset;
    if (range.key === "custom") return { from: range.from!, to: range.to! };
    if (range.key === "session") return session ? { from: session.startedAt, to: now } : null;
    if (range.key === "all") return { from: 0, to: now };
    return { from: now - RANGE_MS[range.key]!, to: now };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [range, session?.id, stamp]);

  const key = device && bounds ? `${device.id}:${range.key}:${bounds.from}:${bounds.to}` : null;
  const tz = displayZone();

  const summary = useApi<SummaryResponse>(key, (signal) =>
    api.get<SummaryResponse>("/api/analytics/summary", { deviceId: device!.id, from: bounds!.from === 0 ? "first" : bounds!.from, to: bounds!.to, tz }, signal));
  const series = useApi<SeriesResponse>(key, async (signal) => {
    if (range.key === "session" && session) {
      return (await api.get<SessionDetailResponse>(`/api/sessions/${encodeURIComponent(session.id)}`, { deviceId: device!.id, tz }, signal)).series;
    }
    const from = bounds!.from === 0 ? "first" : bounds!.from;
    return api.get<SeriesResponse>("/api/analytics/series", { deviceId: device!.id, from, to: bounds!.to, bucket: "auto", tz }, signal);
  });
  const periods = useApi<PeriodsResponse>(device ? `${device.id}:periods:${stamp}` : null, (signal) =>
    api.get<PeriodsResponse>("/api/analytics/periods", { deviceId: device!.id, tz }, signal));

  if (!device) return <><PageHeader title="Profit Analytics" /><Card><Empty title="No game paired yet" /></Card></>;

  const points = series.data?.points ?? [];
  const bucket = series.data?.bucket ?? "hour";
  const showCombined = hasRate(rate);
  const cumulative = plotEarnings(points, rate, true);
  // Per hour over the part of each bucket inside the range: the first and the running bucket are only partly in it.
  const rateData: TimePoint[] = series.data ? ratePoints(points, series.data.from, series.data.to, BUCKET_MS[bucket] ?? 3_600_000) : [];
  const timeData: TimePoint[] = points.map((p) => ({ t: p.t, active: p.activeSec / 60, idle: p.idleSec / 60, fishing: p.fishingSec / 60 }));
  const salesData: TimePoint[] = points.map((p) => ({ t: p.t, sales: p.sales }));
  const bucketMs = BUCKET_MS[bucket];
  const emptyRange = range.key === "session" && !session;

  const s = summary.data;
  const exportQuery = { deviceId: device.id, from: series.data?.from, to: series.data?.to, bucket, tz };

  return (
    <div>
      <PageHeader title="Profit Analytics" hint="Earnings as counted from the scoreboard (or chat), never net profit: spending cannot be seen."
        actions={<RangePicker value={range} onChange={setRange} />} />

      {emptyRange ? (
        <Card><Empty title="No session is running">Start fishing, or pick another range.</Empty></Card>
      ) : (
        <>
          <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
            <Stat label="Money" value={s ? <span title={formatExact(s.totals.money)}>{formatMoney(s.totals.money)}</span> : "…"}
              sub={s?.perFishingHour ? `${formatMoney(s.perFishingHour.money)} per fishing hour` : "–"} />
            <Stat label="Tokens" value={s ? <span title={formatExact(s.totals.tokens)}>{formatAmount(s.totals.tokens)}</span> : "…"}
              sub={s?.perFishingHour ? `${formatAmount(s.perFishingHour.tokens)} per fishing hour` : "–"} />
            <Stat label="Combined" value={s && showCombined ? formatMoney(combinedValue(s.totals.money, s.totals.tokens, rate)) : "–"}
              sub={showCombined ? `1 token = ${formatMoney(rate)}` : "Set a token value in Settings"} />
            <Stat label="Fish caught" value={s ? formatCount(s.totals.fish) : "…"}
              sub={s ? `${formatCount(s.totals.sold)} sold in ${formatCount(s.totals.sales)} sales` : undefined} />
          </div>

          <div className="mt-3 grid gap-3 xl:grid-cols-3">
            <ChartCard className="xl:col-span-2" title="Earnings over time" hint="Running total from the start of the range"
              loading={series.loading} error={series.error} data={cumulative} formatCell={(v) => formatExact(v)}
              series={[{ key: "money", label: "Money", color: SERIES.money }, ...(showCombined ? [{ key: "combined", label: "Combined", color: SERIES.combined }] : [])]}
              actions={<CsvLink href={apiUrl("/api/export/series.csv", exportQuery)} label="CSV" />}>
              <TimeChart data={cumulative} kind={showCombined ? "line" : "area"} height={280} formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)}
                series={[{ key: "money", label: "Money", color: SERIES.money }, ...(showCombined ? [{ key: "combined", label: "Combined", color: SERIES.combined }] : [])]} />
            </ChartCard>
            <Card title="In this range">
              {summary.loading && !s ? <div className="flex h-40 items-center justify-center text-fg-3"><Spinner /></div>
                : summary.error ? <Empty title="Could not load">{summary.error}</Empty>
                : s && (
                  <dl className="divide-y divide-line">
                    <Row label="Money per hour (range)">{formatMoney(s.perWallHour.money)}</Row>
                    <Row label="Tokens per hour (range)">{formatAmount(s.perWallHour.tokens)}</Row>
                    <Row label="Money per minute fishing">{s.perFishingMinute ? formatMoney(s.perFishingMinute.money) : "–"}</Row>
                    <Row label="Tokens per minute fishing">{s.perFishingMinute ? formatAmount(s.perFishingMinute.tokens) : "–"}</Row>
                    <Row label="Fish per fishing hour">{s.perFishingHour ? formatAmount(s.perFishingHour.fish) : "–"}</Row>
                    <Row label="Sessions started">{formatCount(s.sessions)}</Row>
                    <Row label="Average per session">{s.avgPerSession ? `${formatMoney(s.avgPerSession.money)} · ${formatAmount(s.avgPerSession.tokens)} t` : "–"}</Row>
                    <Row label="Active / idle">{formatDuration(s.activeSec)} / {formatDuration(s.idleSec)}
                      {s.activeSec + s.idleSec > 0 && <span className="text-fg-3"> ({formatPercent(s.activeSec / (s.activeSec + s.idleSec))})</span>}</Row>
                    <Row label="Island switches">{formatCount(s.islandSwitches)}</Row>
                    <Row label="Best hour">{s.bestHour ? `${formatDayTime(s.bestHour.t)} · ${formatMoney(s.bestHour.money)}` : "–"}</Row>
                  </dl>
                )}
            </Card>
          </div>

          <div className="mt-3 grid gap-3 lg:grid-cols-2">
            <ChartCard title="Money per hour" hint={`Per ${BUCKET_WORD[bucket]}, scaled to an hour`} loading={series.loading} error={series.error}
              data={rateData} series={[{ key: "money", label: "Money / hour", color: SERIES.money }]} formatCell={(v) => formatExact(v)}>
              <TimeChart data={rateData} kind="bar" bucketMs={bucketMs} formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)}
                series={[{ key: "money", label: "Money / hour", color: SERIES.money }]} />
            </ChartCard>
            <ChartCard title="Tokens per hour" hint={`Per ${BUCKET_WORD[bucket]}, scaled to an hour`} loading={series.loading} error={series.error}
              data={rateData} series={[{ key: "tokens", label: "Tokens / hour", color: SERIES.tokens }]} formatCell={(v) => formatExact(v)}>
              <TimeChart data={rateData} kind="bar" bucketMs={bucketMs} formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)}
                series={[{ key: "tokens", label: "Tokens / hour", color: SERIES.tokens }]} />
            </ChartCard>
            <ChartCard title="Fish per hour" hint={`Per ${BUCKET_WORD[bucket]}, scaled to an hour`} loading={series.loading} error={series.error}
              data={rateData} series={[{ key: "fish", label: "Fish / hour", color: SERIES.fish }]} formatCell={(v) => formatAmount(v)}>
              <TimeChart data={rateData} kind="bar" bucketMs={bucketMs} formatValue={(v) => formatAmount(v)}
                series={[{ key: "fish", label: "Fish / hour", color: SERIES.fish }]} />
            </ChartCard>
            <ChartCard title="Active and idle time" hint={`Minutes per ${BUCKET_WORD[bucket]}`} loading={series.loading} error={series.error}
              data={timeData} formatCell={(v) => v.toFixed(1)}
              series={[{ key: "active", label: "Active", color: SERIES.money }, { key: "idle", label: "Idle", color: SERIES.other }]}>
              <TimeChart data={timeData} kind="bar" stacked bucketMs={bucketMs} formatValue={formatMinutes}
                series={[{ key: "active", label: "Active", color: SERIES.money }, { key: "idle", label: "Idle", color: SERIES.other }]} />
            </ChartCard>
            <ChartCard title="Sales" hint={`Times the inventory was sold, per ${BUCKET_WORD[bucket]}`} loading={series.loading} error={series.error}
              data={salesData} series={[{ key: "sales", label: "Sales", color: SERIES.combined }]} formatCell={(v) => String(v)}>
              <TimeChart data={salesData} kind="bar" integer bucketMs={bucketMs} formatValue={(v) => String(Math.round(v))}
                series={[{ key: "sales", label: "Sales", color: SERIES.combined }]} />
            </ChartCard>
            <ChartCard title="Fishing activity" hint={`Minutes of fishing per ${BUCKET_WORD[bucket]}`} loading={series.loading} error={series.error}
              data={timeData} series={[{ key: "fishing", label: "Fishing", color: SERIES.fish }]} formatCell={(v) => v.toFixed(1)}>
              <TimeChart data={timeData} kind="area" formatValue={formatMinutes}
                series={[{ key: "fishing", label: "Fishing", color: SERIES.fish }]} />
            </ChartCard>
          </div>
        </>
      )}

      <PeriodsSection data={periods.data} loading={periods.loading} error={periods.error} rate={rate} deviceId={device.id} />
    </div>
  );
}

function PeriodsSection({ data, loading, error, rate, deviceId }: { data: PeriodsResponse | null; loading: boolean; error: string | null; rate: string; deviceId: string }) {
  const [view, setView] = useState<"days" | "weeks" | "months">("days");
  const showCombined = hasRate(rate);
  const points: SeriesPoint[] = data ? data[view] : [];
  const plotted = plotEarnings(points, rate, false);
  const series = [{ key: "money", label: "Money", color: SERIES.money }, ...(showCombined ? [{ key: "combined", label: "Combined", color: SERIES.combined }] : [])];
  const bucketMs = { days: 86_400_000, weeks: 604_800_000, months: 2_592_000_000 }[view];
  const rows: Array<[string, keyof PeriodsResponse]> = [
    ["Today", "today"], ["Yesterday", "yesterday"], ["This week", "thisWeek"], ["Last week", "lastWeek"],
    ["This month", "thisMonth"], ["Last month", "lastMonth"], ["Lifetime", "lifetime"],
  ];
  return (
    <div className="mt-3 grid gap-3 xl:grid-cols-3">
      <ChartCard className="xl:col-span-2" title="Earnings by period" hint={{ days: "Last 30 days", weeks: "Last 12 weeks (from Monday)", months: "Last 12 months" }[view]}
        loading={loading} error={error} data={plotted} series={series} formatCell={(v) => formatExact(v)}
        actions={
          <>
            <Segmented label="Period" value={view} onChange={setView} options={[{ value: "days", label: "Daily" }, { value: "weeks", label: "Weekly" }, { value: "months", label: "Monthly" }]} />
            <CsvLink href={apiUrl("/api/export/daily.csv", { deviceId, tz: displayZone() })} label="Daily CSV" />
          </>
        }>
        <TimeChart data={plotted} kind="bar" bucketMs={bucketMs} formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)} series={series} />
      </ChartCard>
      <Card title="Periods" flush>
        {!data ? <div className="flex h-40 items-center justify-center text-fg-3">{error ? error : <Spinner />}</div> : (
          <table className="w-full border-collapse text-[13px]">
            <thead>
              <tr className="text-left text-xs text-fg-3">
                <th className="border-b border-line px-4 py-2 font-medium">Period</th>
                <th className="border-b border-line px-3 py-2 text-right font-medium">Money</th>
                <th className="border-b border-line px-4 py-2 text-right font-medium">Tokens</th>
              </tr>
            </thead>
            <tbody>
              {rows.map(([label, k]) => {
                const p = data[k] as PeriodsResponse["today"];
                return (
                  <tr key={k}>
                    <td className="border-b border-line/60 px-4 py-2 text-fg-2" title={`${formatDate(p.from)} – ${formatDate(Math.max(p.from, p.to - 1))}`}>{label}</td>
                    <td className="num border-b border-line/60 px-3 py-2 text-right text-fg" title={formatExact(p.money)}>{formatMoney(p.money)}</td>
                    <td className="num border-b border-line/60 px-4 py-2 text-right text-fg" title={formatExact(p.tokens)}>{formatAmount(p.tokens)}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  );
}

export function CsvLink({ href, label }: { href: string; label: string }) {
  return (
    <a href={href} download className="inline-flex h-8 items-center gap-1.5 rounded-md px-2 text-xs text-fg-2 hover:bg-hover hover:text-fg">
      <Download size={14} /> {label}
    </a>
  );
}
