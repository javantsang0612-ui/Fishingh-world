import { useEffect, useMemo, useState } from "react";
import type { CommandInfo, CommandsResponse, SettingsResponse } from "@shared/api-types.ts";
import { api, errorText } from "../lib/api.ts";
import { live, newerCommand } from "../lib/live.ts";
import { useApi, useNow } from "../lib/useApi.ts";
import { formatFull, timeAgo } from "../lib/format.ts";
import { Card, Empty, PageHeader } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { Switch } from "../ui/Fields.tsx";
import { StatusPill } from "../ui/StatusPill.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { useToast } from "../ui/Toast.tsx";
import { COMMAND_LABEL, COMMAND_STATUS, CommandLine, ControlButtons, isUnfinished, useRemote } from "../features/commands.tsx";
import { IntervalPicker, intervalLabel } from "../features/screenshotInterval.tsx";

const PAGE = 25;

export default function ControlPage() {
  const { snapshot, device, status, commands, canSend, send } = useRemote();
  const toast = useToast();
  const now = useNow(1000);
  const settings = snapshot.overview!.settings;
  const state = snapshot.overview!.state;
  const [offset, setOffset] = useState(0);
  const history = useApi<CommandsResponse>(device ? `${device.id}:${offset}` : null, (signal) =>
    api.get<CommandsResponse>("/api/commands", { deviceId: device!.id, limit: PAGE, offset }, signal));

  // Pushed command updates replace the loaded rows, so statuses move on without reloading; a
  // cached entry never hides a row the backend has as further along (Refresh always corrects).
  const rows = useMemo(() => {
    const items = history.data?.items ?? [];
    return items.map((c) => newerCommand(snapshot.commands[c.id], c));
  }, [history.data, snapshot.commands]);
  // A new command shows on the first page as soon as it is sent.
  useEffect(() => live.onMessage((m) => {
    if (m.t === "command" && offset === 0 && !history.data?.items.some((c) => c.id === m.command.id)) {
      history.setData((old) => (old ? { ...old, items: [m.command, ...old.items].slice(0, PAGE), total: old.total + 1 } : old));
    }
  }), [offset, history]);

  const recent = commands.filter((c) => isUnfinished(c) || now - (c.finishedAt ?? c.createdAt) < 60_000).slice(0, 4);
  const auto = settings.autoScreenshots;
  const interval = settings.screenshotIntervalSec;
  const [savingAuto, setSavingAuto] = useState(false);

  const changeAuto = async (enabled: boolean, intervalSec: number) => {
    setSavingAuto(true);
    try {
      if (canSend) {
        await send("set_auto_screenshots", { enabled, intervalSec });
      } else {
        await api.put<SettingsResponse>("/api/settings", { autoScreenshots: enabled, screenshotIntervalSec: intervalSec });
        toast.good("Saved. The game picks this up when it connects.");
      }
    } catch (error) {
      toast.error(errorText(error));
    } finally {
      setSavingAuto(false);
    }
  };

  return (
    <div>
      <PageHeader title="Remote Control" hint={device ? `${device.name} · ${status.label}` : "No game paired"}
        actions={<StatusPill tone={status.tone} live={status.level === "running"}>{status.label}</StatusPill>} />
      <div className="grid gap-3 xl:grid-cols-3">
        <Card title="Routine" hint={status.explain} className="xl:col-span-2">
          <ControlButtons />
          {recent.length > 0 && (
            <div className="mt-4 space-y-2">
              <div className="label-caps">Just now</div>
              {recent.map((c) => <CommandLine key={c.id} command={c} />)}
            </div>
          )}
        </Card>
        <Card title="Automatic screenshots" hint={state?.screenshots?.lastAt ? `Last one ${timeAgo(state.screenshots.lastAt, now + snapshot.clockOffset)}` : undefined}>
          <Switch checked={auto} disabled={savingAuto} onChange={(on) => void changeAuto(on, interval)}
            label={auto ? "On" : "Off"} hint={`Every ${intervalLabel(interval)} while the game is on the server.`} />
          <div className="mt-3">
            <IntervalPicker key={interval} valueSec={interval} disabled={savingAuto} onChange={(sec) => void changeAuto(auto, sec)} />
          </div>
          {savingAuto && <p className="mt-2 flex items-center gap-2 text-xs text-fg-2"><Spinner size={12} /> Applying…</p>}
        </Card>
      </div>

      <Card title="Command history" hint="Every remote command, who sent it and what became of it." className="mt-3" flush
        actions={<Button size="sm" variant="ghost" onClick={history.reload}>Refresh</Button>}>
        {history.error ? <Empty title="Could not load the history">{history.error}</Empty>
          : !history.data ? <div className="flex h-32 items-center justify-center text-fg-3"><Spinner /></div>
          : rows.length === 0 ? <Empty title="No commands sent yet" />
          : <CommandTable rows={rows} />}
        {history.data && history.data.total > PAGE && (
          <div className="flex items-center justify-between border-t border-line px-4 py-2 text-xs text-fg-2">
            <span>{offset + 1}–{Math.min(offset + PAGE, history.data.total)} of {history.data.total}</span>
            <div className="flex gap-2">
              <Button size="sm" disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - PAGE))}>Newer</Button>
              <Button size="sm" disabled={offset + PAGE >= history.data.total} onClick={() => setOffset(offset + PAGE)}>Older</Button>
            </div>
          </div>
        )}
      </Card>
    </div>
  );
}

function CommandTable({ rows }: { rows: CommandInfo[] }) {
  return (
    <div className="overflow-x-auto">
      <table className="w-full min-w-[640px] border-collapse text-[13px]">
        <thead>
          <tr className="text-left text-xs text-fg-3">
            <th className="border-b border-line px-4 py-2 font-medium">Sent</th>
            <th className="border-b border-line px-3 py-2 font-medium">Command</th>
            <th className="border-b border-line px-3 py-2 font-medium">Status</th>
            <th className="border-b border-line px-3 py-2 font-medium">Result</th>
            <th className="border-b border-line px-4 py-2 font-medium">From</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((c) => {
            const s = COMMAND_STATUS[c.status];
            const text = c.type === "chat" || c.type === "command" ? String((c.args as { text?: unknown }).text ?? "") : null;
            const took = c.finishedAt ? ((c.finishedAt - c.createdAt) / 1000).toFixed(1) + " s" : null;
            return (
              <tr key={c.id} className="align-top">
                <td className="num whitespace-nowrap border-b border-line/60 px-4 py-2 text-fg-2" title={formatFull(c.createdAt)}>{formatFull(c.createdAt)}</td>
                <td className="border-b border-line/60 px-3 py-2 text-fg">
                  {COMMAND_LABEL[c.type]}
                  {text && <div className="max-w-[260px] truncate font-mono text-xs text-fg-2">{c.type === "command" ? "/" : ""}{text}</div>}
                </td>
                <td className="border-b border-line/60 px-3 py-2"><StatusPill tone={s.tone} live={isUnfinished(c)}>{s.label}</StatusPill></td>
                <td className="border-b border-line/60 px-3 py-2 text-fg-2">
                  <span className={c.status === "failed" ? "text-critical" : ""}>{c.message ?? "–"}</span>
                  {took && <span className="num block text-xs text-fg-3">took {took}</span>}
                </td>
                <td className="border-b border-line/60 px-4 py-2 text-xs text-fg-2">
                  {c.username}
                  {c.ip && <span className="num block text-fg-3">{c.ip}</span>}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
