import { useState } from "react";
import type { ReactNode } from "react";
import { BarChart3, Table2 } from "lucide-react";
import { Card, Empty } from "../ui/Card.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { formatDayTime } from "../lib/format.ts";
import type { SeriesDef } from "./theme.ts";
import type { TimePoint } from "./TimeChart.tsx";

export interface ChartCardProps {
  title: ReactNode;
  hint?: ReactNode;
  /** Extra controls in the header, left of the chart/table switch. */
  actions?: ReactNode;
  loading?: boolean;
  error?: string | null;
  /** The points behind the chart; they also feed the table view. */
  data: TimePoint[];
  series: SeriesDef[];
  /** Exact form of a value for the table view. */
  formatCell: (value: number) => string;
  /** What the card says when there is nothing to plot. */
  emptyText?: string;
  children: ReactNode;
  className?: string;
}

/**
 * A chart in a card, with the same numbers available as a table (for exact reading and for
 * anyone the colours do not work for), and honest loading, error and empty states.
 */
export function ChartCard({
  title, hint, actions, loading = false, error = null, data, series, formatCell, emptyText, children, className,
}: ChartCardProps) {
  const [table, setTable] = useState(false);
  const empty = !loading && !error && data.length === 0;
  return (
    <Card
      title={title} hint={hint} className={className}
      actions={
        <>
          {actions}
          <button
            type="button" onClick={() => setTable((value) => !value)} aria-pressed={table}
            aria-label={table ? "Show the chart" : "Show the numbers as a table"}
            title={table ? "Show the chart" : "Show the numbers as a table"}
            className="flex size-8 items-center justify-center rounded-md text-fg-2 hover:bg-hover hover:text-fg"
          >
            {table ? <BarChart3 size={16} /> : <Table2 size={16} />}
          </button>
        </>
      }
    >
      {error ? (
        <Empty title="This chart could not be loaded">{error}</Empty>
      ) : loading && data.length === 0 ? (
        <div className="flex h-40 items-center justify-center text-fg-3"><Spinner label="Loading" /></div>
      ) : empty ? (
        <Empty title="Nothing recorded in this range">{emptyText ?? "Data appears here once the mod has been fishing."}</Empty>
      ) : table ? (
        <div className="max-h-72 overflow-auto">
          <table className="w-full border-collapse text-xs">
            <thead className="sticky top-0 bg-card">
              <tr className="text-left text-fg-3">
                <th className="border-b border-line py-1.5 pr-3 font-medium">Time</th>
                {series.map((s) => (
                  <th key={s.key} className="border-b border-line px-3 py-1.5 text-right font-medium">{s.label}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {data.map((point) => (
                <tr key={point.t} className="text-fg">
                  <td className="num border-b border-line/60 py-1.5 pr-3 text-fg-2">{formatDayTime(point.t)}</td>
                  {series.map((s) => (
                    <td key={s.key} className="num border-b border-line/60 px-3 py-1.5 text-right">
                      {Number.isFinite(point[s.key]) ? formatCell(point[s.key] as number) : "–"}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        children
      )}
    </Card>
  );
}
