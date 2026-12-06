/*
 * Development only: every shared component on one page with made-up values, to check the look.
 * It is not part of the production build (which only bundles index.html) and never talks to the
 * backend. Open /dev-gallery.html while `npm run dev` runs.
 */
import { StrictMode, useState } from "react";
import { createRoot } from "react-dom/client";
import { MemoryRouter } from "react-router-dom";
import { Camera, Play, Square } from "lucide-react";
import "../styles.css";
import { AppShell } from "../layout/AppShell.tsx";
import { Banner, Card, Empty, PageHeader, Row, Stat } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { StatusPill } from "../ui/StatusPill.tsx";
import { Field, Input, Segmented, Select, Switch } from "../ui/Fields.tsx";
import { ConfirmDialog } from "../ui/Dialog.tsx";
import { ToastProvider, useToast } from "../ui/Toast.tsx";
import { ChartCard } from "../charts/ChartCard.tsx";
import { TimeChart } from "../charts/TimeChart.tsx";
import { SERIES } from "../charts/theme.ts";
import { formatAmount, formatExact, formatMoney } from "../lib/format.ts";

const start = Date.UTC(2026, 11, 5, 8, 0, 0);
const points = Array.from({ length: 49 }, (_, i) => ({
  t: start + i * 30 * 60_000,
  money: Math.round(4.2e11 * i + 6e10 * Math.sin(i / 3) * i),
  combined: Math.round(4.9e11 * i + 6e10 * Math.sin(i / 3) * i),
}));
const bars = Array.from({ length: 24 }, (_, i) => ({
  t: start + i * 3_600_000,
  tokens: Math.round(14000 + 6000 * Math.sin(i / 2.4) + (i % 5) * 900),
}));

function Body() {
  const toast = useToast();
  const [range, setRange] = useState("24h");
  const [auto, setAuto] = useState(true);
  const [confirm, setConfirm] = useState(false);
  return (
    <AppShell
      status={{ tone: "good", label: "Fishing", detail: "Example device · updated just now", live: true }}
      onSignOut={() => toast.show("Sign out pressed")}
      banner={<Banner tone="warning" title="Example banner">This page shows made-up values and is for development only.</Banner>}
    >
      <PageHeader title="Component gallery" hint="Made-up values, development only"
        actions={<Segmented label="Range" value={range} onChange={setRange} options={["1h", "6h", "24h", "7d", "30d", "All"].map((v) => ({ value: v, label: v }))} />} />
      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        <Stat label="Money earned" value={formatMoney("20412550000000")} sub={`${formatMoney("851000000000")} / hour`} />
        <Stat label="Tokens earned" value={formatAmount("412550")} sub="17.2K / hour" />
        <Stat label="Combined" value={formatMoney("24538050000000")} sub="at 10M per token" />
        <Stat label="Fish caught" value="18,204" sub="Inventory 61%" />
      </div>
      <div className="mt-3 grid gap-3 lg:grid-cols-3">
        <ChartCard className="lg:col-span-2" title="Earnings" hint="Cumulative, last 24 hours" data={points}
          series={[{ key: "money", label: "Money", color: SERIES.money }, { key: "combined", label: "Combined", color: SERIES.combined }]}
          formatCell={(v) => formatExact(v)}>
          <TimeChart data={points} kind="line" formatValue={(v) => formatAmount(v)} formatExact={(v) => formatExact(v)}
            series={[{ key: "money", label: "Money", color: SERIES.money }, { key: "combined", label: "Combined", color: SERIES.combined }]} />
        </ChartCard>
        <Card title="Remote control" hint="Example device">
          <div className="grid grid-cols-2 gap-2">
            <Button variant="primary" size="lg" icon={<Play size={16} />} onClick={() => toast.good("Start pressed")}>Start</Button>
            <Button size="lg" icon={<Square size={15} />} onClick={() => setConfirm(true)}>Stop</Button>
            <Button size="lg" icon={<Camera size={16} />} busy>Screenshot</Button>
            <Button size="lg" variant="danger" onClick={() => toast.error("Example error text")}>Danger</Button>
          </div>
          <dl className="mt-3 divide-y divide-line">
            <Row label="Status"><StatusPill tone="good" live>Fishing</StatusPill></Row>
            <Row label="Island">Sakura Island</Row>
            <Row label="Minecraft"><StatusPill tone="warning">Reconnecting</StatusPill></Row>
            <Row label="Last error"><StatusPill tone="critical">Example</StatusPill></Row>
          </dl>
          <Switch checked={auto} onChange={setAuto} label="Automatic screenshots" hint="Every 20 minutes" />
        </Card>
        <ChartCard className="lg:col-span-2" title="Tokens per hour" data={bars}
          series={[{ key: "tokens", label: "Tokens", color: SERIES.tokens }]} formatCell={(v) => formatExact(v)}>
          <TimeChart data={bars} kind="bar" bucketMs={3_600_000} formatValue={(v) => formatAmount(v)}
            series={[{ key: "tokens", label: "Tokens", color: SERIES.tokens }]} />
        </ChartCard>
        <Card title="Form">
          <div className="space-y-3">
            <Field label="Token value" hint="Money per token">{(id) => <Input id={id} defaultValue="10000000" inputMode="decimal" />}</Field>
            <Field label="Interval">{(id) => <Select id={id} defaultValue="20"><option value="20">20 minutes</option><option value="30">30 minutes</option></Select>}</Field>
          </div>
        </Card>
        <Card title="Empty state" className="lg:col-span-3"><Empty title="No screenshots yet">They appear here once the mod has uploaded one.</Empty></Card>
      </div>
      <ConfirmDialog open={confirm} onClose={() => setConfirm(false)} onConfirm={() => setConfirm(false)} title="Stop fishing?" confirmLabel="Stop" danger>
        The routine stops and stays off until it is started again.
      </ConfirmDialog>
    </AppShell>
  );
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <MemoryRouter><ToastProvider><Body /></ToastProvider></MemoryRouter>
  </StrictMode>,
);
