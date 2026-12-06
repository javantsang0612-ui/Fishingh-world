import { cn } from "../lib/cn.ts";
import { useEffect, useRef } from "react";
import { Link } from "react-router-dom";
import { ArrowRight, Camera } from "lucide-react";
import type { SeriesResponse } from "@shared/api-types.ts";
import { api } from "../lib/api.ts";
import { live, useLive } from "../lib/live.ts";
import { useApi, useNow } from "../lib/useApi.ts";
import { combinedValue, perHour } from "../lib/decimal.ts";
import {
  displayZone, formatAmount, formatCount, formatDuration, formatExact, formatFull, formatMoney, formatPercent, timeAgo,
} from "../lib/format.ts";
import { activityLabel, deviceStatus, extraDetail } from "../lib/status.ts";
import { Card, Empty, Row, Stat } from "../ui/Card.tsx";
import { StatusPill } from "../ui/StatusPill.tsx";
import type { Tone } from "../ui/StatusPill.tsx";
import { ChartCard } from "../charts/ChartCard.tsx";
import { TimeChart } from "../charts/TimeChart.tsx";
import { SERIES } from "../charts/theme.ts";
import { ControlButtons } from "../features/commands.tsx";
import { ActivityList } from "../features/activity.tsx";
import { ScreenshotImage, ScreenshotViewer } from "../features/screenshots.tsx";
import { hasRate, plotEarnings } from "../features/earnings.ts";
import { useState } from "react";

const DAY = 86_400_000;

export function OverviewPage() {
  const snapshot = useLive();
  const overview = snapshot.overview!;
  const now = useNow(1000);
  const serverNow = now + snapshot.clockOffset;
  const { device, state, stateAt, settings, lifetime, lastHour, today, latestScreenshot } = overview;
  const status = deviceStatus(snapshot.link, device, state, stateAt);
  const rate = settings.tokenRate;
  const [viewing, setViewing] = useState(false);

  // The last 24 hours, reloaded when the backend says the totals moved (at most twice a minute).
  const [chartKey, setChartKey] = useState(() => Math.floor(Date.now() / 60_000));
  const lastReload = useRef(0);
  useEffect(() => live.onMessage((message) => {
    if (message.t === "totals" && Date.now() - lastReload.current > 30_000) {
      lastReload.current = Date.now();
      setChartKey(Date.now());
    }
  }), []);
  const series = useApi<SeriesResponse>(device ? `${device.id}:${chartKey}` : null, (signal) => {
    const to = Date.now() + snapshot.clockOffset;
    return api.get<SeriesResponse>("/api/analytics/series", { deviceId: device!.id, from: to - DAY, to, bucket: "15min", tz: displayZone() }, signal);
  });
  const chartData = series.data ? plotEarnings(series.data.points, rate, true) : [];
  const showCombined = hasRate(rate);
  const chartSeries = showCombined
    ? [{ key: "money", label: "Money", color: SERIES.money }, { key: "combined", label: "Combined", color: SERIES.combined }]
    : [{ key: "money", label: "Money", color: SERIES.money }];

  if (!device) {
    return (
      <Card>
        <Empty title="No game paired yet">
          Open <Link to="/settings" className="text-accent hover:underline">Settings</Link> to create a pairing code, then enter it in the mod's online settings in Minecraft.
        </Empty>
      </Card>
    );
  }

  const session = state?.session ?? null;
  const inv = state?.inventory ?? null;
  const invShare = inv && inv.total > 0 ? inv.used / inv.total : null;
  const sessionSec = session ? session.durationSec + (status.level === "running" && stateAt ? Math.max(0, (serverNow - stateAt) / 1000) : 0) : null;
  const stale = status.stale;

  return (
    <div className={stale ? "[&_.live-figure]:opacity-60" : ""}>
      <h1 className="sr-only">Overview</h1>
      <div className="grid grid-cols-2 gap-3 xl:grid-cols-4">
        <Stat className="live-figure" label="Money earned" value={<span title={formatExact(lifetime.money)}>{formatMoney(lifetime.money)}</span>}
          sub={`Today ${formatMoney(today.money)}`} />
        <Stat className="live-figure" label="Tokens earned" value={<span title={formatExact(lifetime.tokens)}>{formatAmount(lifetime.tokens)}</span>}
          sub={`Today ${formatAmount(today.tokens)}`} />
        <Stat className="live-figure" label="Combined earnings"
          value={showCombined ? <span title={formatExact(combinedValue(lifetime.money, lifetime.tokens, rate))}>{formatMoney(combinedValue(lifetime.money, lifetime.tokens, rate))}</span> : "–"}
          sub={showCombined ? `1 token = ${formatMoney(rate)}` : <Link to="/settings" className="text-accent hover:underline">Set a token value</Link>} />
        <Stat className="live-figure" label="Last 60 minutes" value={formatMoney(lastHour.money)}
          sub={`${formatAmount(lastHour.tokens)} tokens · ${formatCount(lastHour.fish)} fish`} />
      </div>

      <div className="mt-3 grid gap-3 lg:grid-cols-2 xl:grid-cols-3">
        <Card title="Status" hint={status.explain}
          actions={<StatusPill tone={status.tone} live={status.level === "running"}>{status.label}</StatusPill>}>
          <dl className="divide-y divide-line">
            <Row label="Website link"><Chain ok={snapshot.link === "live"} good="Live" bad={snapshot.link === "connecting" ? "Connecting" : "Reconnecting"} /></Row>
            <Row label="Game" title={device.lastSeenAt ? formatFull(device.lastSeenAt) : undefined}>
              <Chain ok={device.online} good={device.name} bad={`Offline · ${timeAgo(device.lastSeenAt, serverNow)}`} />
            </Row>
            <Row label="Minecraft">
              {status.stale
                ? <span className="text-fg-3">{state?.inWorld && state.server ? `Last known: ${state.server}` : "Unknown"}</span>
                : <Chain ok={state?.inWorld === true} good={state?.server ?? "On the server"} bad="Not on the server" warn />}
            </Row>
            <Row label="Routine" title={status.stale ? "Last known, from before the connection was lost" : undefined}>
              <span className={cn("live-figure", status.stale && "text-fg-3")}>{status.stale && state ? "Last known: " : null}{state ? activityLabel(state.mod.status) : "–"}{state && extraDetail(state.mod.detail, activityLabel(state.mod.status)) ? <span className="text-fg-2"> · {state.mod.detail}</span> : null}</span>
            </Row>
            <Row label="Island"><span className={cn("live-figure", status.stale && "text-fg-3")}>{state?.island ?? "–"}</span></Row>
            <Row label="Inventory">
              {inv ? (
                <span className="live-figure inline-flex items-center gap-2">
                  <span className="h-1.5 w-20 overflow-hidden rounded-full bg-hover" aria-hidden>
                    <span className="block h-full rounded-full" style={{ width: `${Math.min(100, (invShare ?? 0) * 100)}%`, background: (invShare ?? 0) > 0.9 ? "var(--color-warning)" : "var(--color-accent)" }} />
                  </span>
                  {inv.used}/{inv.total} · {formatPercent(invShare)}
                </span>
              ) : "–"}
            </Row>
            <Row label="Last catch"><span className="live-figure">{state?.lastCatchAt ? timeAgo(state.lastCatchAt, serverNow) : "–"}</span></Row>
            <Row label="Last update" title={stateAt ? formatFull(stateAt) : undefined}>{timeAgo(stateAt, serverNow)}</Row>
          </dl>
          {state?.mod.error && <p className="mt-2 rounded-md border border-critical/40 bg-critical/10 px-3 py-2 text-xs text-fg">{state.mod.error}</p>}
        </Card>

        <Card title="Remote control" actions={<Link to="/control" className="inline-flex items-center gap-1 text-xs text-fg-2 hover:text-fg">More <ArrowRight size={13} /></Link>}>
          <ControlButtons compact />
          <dl className="mt-3 divide-y divide-line border-t border-line pt-1">
            <Row label="Session time"><span className="live-figure">{sessionSec !== null ? formatDuration(sessionSec) : "No session"}</span></Row>
            <Row label="Session earnings">
              <span className="live-figure">{session ? `${formatMoney(session.money)} · ${formatAmount(session.tokens)} tokens` : "–"}</span>
            </Row>
            <Row label="Session rate">
              <span className="live-figure">{session && session.activeSec > 0 ? `${formatMoney(perHour(session.money, session.activeSec))}/h · ${formatAmount(perHour(session.tokens, session.activeSec))} tokens/h` : "–"}</span>
            </Row>
            <Row label="Fish caught / sold"><span className="live-figure">{formatCount(lifetime.fish)} / {formatCount(lifetime.sold)}</span></Row>
            <Row label="Sessions · fishing time">{formatCount(state?.totals?.sessions)} · {formatDuration(lifetime.fishingSec)}</Row>
          </dl>
        </Card>

        <Card title="Latest screenshot" className="lg:col-span-2 xl:col-span-1"
          hint={latestScreenshot ? `${timeAgo(latestScreenshot.takenAt, serverNow)} · ${latestScreenshot.reason === "manual" ? "requested" : "automatic"}` : undefined}
          actions={<Link to="/screenshots" className="inline-flex items-center gap-1 text-xs text-fg-2 hover:text-fg">All <ArrowRight size={13} /></Link>}>
          {latestScreenshot ? (
            <button type="button" onClick={() => setViewing(true)} className="block w-full overflow-hidden rounded-md border border-line" aria-label="Enlarge the screenshot">
              <ScreenshotImage shot={latestScreenshot} className="block aspect-video w-full bg-page object-cover" />
            </button>
          ) : (
            <Empty title="No screenshots yet" icon={<Camera size={22} />}>They appear here once the game sends one.</Empty>
          )}
        </Card>
      </div>

      <div className="mt-3 grid gap-3 xl:grid-cols-3">
        <ChartCard className="xl:col-span-2" title="Earnings, last 24 hours" hint="Running total since 24 hours ago"
          loading={series.loading} error={series.error} data={chartData} series={chartSeries} formatCell={(v) => formatExact(v)}
          actions={<Link to="/analytics" className="inline-flex items-center gap-1 text-xs text-fg-2 hover:text-fg">Analytics <ArrowRight size={13} /></Link>}>
          <TimeChart data={chartData} series={chartSeries} kind={showCombined ? "line" : "area"} height={260}
            formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)} />
        </ChartCard>
        <Card title="Recent activity" flush actions={<Link to="/activity" className="inline-flex items-center gap-1 text-xs text-fg-2 hover:text-fg">All <ArrowRight size={13} /></Link>}>
          {overview.activity.length ? (
            <div className="px-4"><ActivityList items={overview.activity.slice(0, 8)} dense /></div>
          ) : (
            <Empty title="No activity yet" />
          )}
        </Card>
      </div>

      <ScreenshotViewer shot={viewing ? latestScreenshot : null} onClose={() => setViewing(false)} />
    </div>
  );
}

function Chain({ ok, good, bad, warn = false }: { ok: boolean; good: string; bad: string; warn?: boolean }) {
  const tone: Tone = ok ? "good" : warn ? "warning" : "critical";
  return (
    <span className="inline-flex items-center gap-1.5">
      <span className={`size-2 rounded-full ${tone === "good" ? "bg-good" : tone === "warning" ? "bg-warning" : "bg-critical"}`} aria-hidden />
      {ok ? good : bad}
    </span>
  );
}
