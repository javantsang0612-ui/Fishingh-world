import { useMemo } from "react";
import {
  Area, AreaChart, Bar, BarChart, CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from "recharts";
import { formatDay, formatDayTime, formatFull, formatTime } from "../lib/format.ts";
import { CHART } from "./theme.ts";
import type { SeriesDef } from "./theme.ts";

export type TimePoint = { t: number } & Record<string, number>;

export interface TimeChartProps {
  data: TimePoint[];
  series: SeriesDef[];
  /** line: a level over time. area: one cumulative series. bar: an amount per time bucket. */
  kind?: "line" | "area" | "bar";
  height?: number;
  /** Short form for the axis and the tooltip ("489.55B"). */
  formatValue: (value: number) => string;
  /** Exact form for the tooltip's second line, when the short one hides digits. */
  formatExact?: (value: number) => string;
  /** The time span shown; defaults to the data's own. */
  from?: number;
  to?: number;
  /** Width of one bar's bucket in milliseconds, so the tooltip can name the span it covers. */
  bucketMs?: number;
  stacked?: boolean;
  /** Whole numbers only on the value axis (counts such as sales). */
  integer?: boolean;
}

/**
 * The one chart every time series on the site uses: thin marks, a quiet grid, one value axis, a
 * crosshair with a tooltip that gives the exact value and time, and a legend when there is more
 * than one series.
 */
export function TimeChart({
  data, series, kind = "line", height = 240, formatValue, formatExact, from, to, bucketMs, stacked = false, integer = false,
}: TimeChartProps) {
  const span = useMemo(() => {
    const first = from ?? data[0]?.t ?? 0;
    const last = to ?? data[data.length - 1]?.t ?? first;
    return { first, last, long: last - first > 36 * 3_600_000 };
  }, [data, from, to]);
  const tick = (ms: number) => (span.long ? formatDay(ms) : formatTime(ms));
  const margin = { top: 8, right: 12, bottom: 0, left: 0 };
  const axis = { stroke: CHART.axis, tick: { fill: CHART.tick, fontSize: 11 }, tickLine: false as const };
  const yAxis = (
    <YAxis
      {...axis} axisLine={false} width={56} tickFormatter={formatValue} allowDecimals={!integer}
      domain={[0, "auto"]} tickMargin={4}
    />
  );
  const grid = <CartesianGrid stroke={CHART.grid} vertical={false} />;
  const tooltip = (
    <Tooltip
      isAnimationActive={false}
      cursor={kind === "bar" ? { fill: "#ffffff", fillOpacity: 0.04 } : { stroke: CHART.cursor, strokeWidth: 1 }}
      content={(props) => (
        <ChartTooltip
          active={props.active} at={typeof props.label === "number" ? props.label : Number(props.label)}
          values={(props.payload ?? []).map((entry) => ({ key: String(entry.dataKey), value: Number(entry.value) }))}
          series={series} formatValue={formatValue} formatExact={formatExact} bucketMs={kind === "bar" ? bucketMs : undefined}
        />
      )}
    />
  );
  let chart;
  if (kind === "bar") {
    chart = (
      <BarChart data={data} margin={margin} barCategoryGap="18%" barGap={2}>
        {grid}
        <XAxis {...axis} dataKey="t" tickFormatter={tick} minTickGap={28} tickMargin={6} />
        {yAxis}
        {tooltip}
        {series.map((s, index) => (
          <Bar
            key={s.key} dataKey={s.key} name={s.label} fill={s.color} isAnimationActive={false} maxBarSize={28}
            stackId={stacked ? "stack" : undefined}
            radius={stacked && index < series.length - 1 ? 0 : [4, 4, 0, 0]}
            stroke={stacked ? CHART.surface : undefined} strokeWidth={stacked ? 2 : 0}
          />
        ))}
      </BarChart>
    );
  } else {
    const xAxis = (
      <XAxis
        {...axis} dataKey="t" type="number" scale="time" domain={[span.first, span.last]}
        tickFormatter={tick} minTickGap={36} tickMargin={6} allowDuplicatedCategory={false}
      />
    );
    chart = kind === "area" ? (
      <AreaChart data={data} margin={margin}>
        {grid}{xAxis}{yAxis}{tooltip}
        {series.map((s) => (
          <Area
            key={s.key} dataKey={s.key} name={s.label} type="monotone" stroke={s.color} strokeWidth={2}
            fill={s.color} fillOpacity={0.12} isAnimationActive={false} dot={false}
            activeDot={{ r: 4, stroke: CHART.surface, strokeWidth: 2 }} connectNulls
          />
        ))}
      </AreaChart>
    ) : (
      <LineChart data={data} margin={margin}>
        {grid}{xAxis}{yAxis}{tooltip}
        {series.map((s) => (
          <Line
            key={s.key} dataKey={s.key} name={s.label} type="monotone" stroke={s.color} strokeWidth={2}
            isAnimationActive={false} dot={false} activeDot={{ r: 4, stroke: CHART.surface, strokeWidth: 2 }} connectNulls
          />
        ))}
      </LineChart>
    );
  }
  return (
    <div>
      {series.length > 1 && <Legend series={series} />}
      <div style={{ height }} className="w-full">
        <ResponsiveContainer width="100%" height="100%">{chart}</ResponsiveContainer>
      </div>
    </div>
  );
}

export function Legend({ series }: { series: SeriesDef[] }) {
  return (
    <ul className="mb-2 flex flex-wrap gap-x-4 gap-y-1">
      {series.map((s) => (
        <li key={s.key} className="flex items-center gap-1.5 text-xs text-fg-2">
          <span className="h-2 w-3 rounded-[2px]" style={{ background: s.color }} aria-hidden />
          {s.label}
        </li>
      ))}
    </ul>
  );
}

function ChartTooltip({
  active, at, values, series, formatValue, formatExact, bucketMs,
}: {
  active?: boolean; at: number; values: Array<{ key: string; value: number }>; series: SeriesDef[];
  formatValue: (value: number) => string; formatExact?: (value: number) => string; bucketMs?: number;
}) {
  if (!active || values.length === 0 || !Number.isFinite(at)) return null;
  const when = bucketMs
    ? `${formatDayTime(at)} – ${bucketMs >= 86_400_000 ? formatDay(at + bucketMs - 1) : formatTime(at + bucketMs)}`
    : formatFull(at);
  return (
    <div className="rounded-md border border-line-strong bg-raised px-3 py-2 shadow-xl">
      <div className="num mb-1 text-[11px] text-fg-3">{when}</div>
      {series.map((s) => {
        const entry = values.find((value) => value.key === s.key);
        if (!entry || !Number.isFinite(entry.value)) return null;
        const short = formatValue(entry.value);
        const exact = formatExact?.(entry.value);
        return (
          <div key={s.key} className="flex items-center gap-2 text-xs">
            <span className="h-2 w-3 shrink-0 rounded-[2px]" style={{ background: s.color }} aria-hidden />
            <span className="text-fg-2">{s.label}</span>
            <span className="num ml-auto pl-4 font-semibold text-fg">{short}</span>
            {exact !== undefined && exact !== short && <span className="num text-fg-3">({exact})</span>}
          </div>
        );
      })}
    </div>
  );
}
