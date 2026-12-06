import { intervalLabel } from "../features/screenshotInterval.tsx";
import { useCallback, useEffect, useState } from "react";
import { Camera } from "lucide-react";
import type { ScreenshotInfo, ScreenshotsResponse } from "@shared/api-types.ts";
import { api, errorText } from "../lib/api.ts";
import { live, useLive } from "../lib/live.ts";
import { formatDate, formatMoney, formatTime, timeAgo, toLocalInput } from "../lib/format.ts";
import { useNow } from "../lib/useApi.ts";
import { Card, Empty, PageHeader } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { Input } from "../ui/Fields.tsx";
import { ConfirmDialog } from "../ui/Dialog.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { useToast } from "../ui/Toast.tsx";
import { ScreenshotImage, ScreenshotViewer } from "../features/screenshots.tsx";
import { useRemote } from "../features/commands.tsx";

const PAGE = 48;

export default function ScreenshotsPage() {
  const snapshot = useLive();
  const device = snapshot.overview!.device;
  const settings = snapshot.overview!.settings;
  const toast = useToast();
  const now = useNow(5000);
  const { canSend, busyScreenshot, send, sending } = useRemote();
  const [day, setDay] = useState("");
  const [items, setItems] = useState<ScreenshotInfo[]>([]);
  const [next, setNext] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [open, setOpen] = useState<number | null>(null);
  const [deleting, setDeleting] = useState<ScreenshotInfo | null>(null);
  const [busyDelete, setBusyDelete] = useState(false);

  // A day filter is a local calendar day: from its midnight to the next.
  const range = (() => {
    if (!day) return { from: undefined, to: undefined };
    const start = new Date(`${day}T00:00`);
    const end = new Date(start);
    end.setDate(end.getDate() + 1);
    return { from: start.getTime(), to: end.getTime() };
  })();

  const load = useCallback(async (before: string | null) => {
    if (!device) return;
    setLoading(true);
    setError(null);
    try {
      const res = await api.get<ScreenshotsResponse>("/api/screenshots", { deviceId: device.id, limit: PAGE, before, from: range.from, to: range.to });
      setItems((old) => (before ? [...old, ...res.items.filter((i) => !old.some((o) => o.id === i.id))] : res.items));
      setNext(res.nextBefore);
    } catch (e) {
      setError(errorText(e));
    } finally {
      setLoading(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [device?.id, day]);

  useEffect(() => {
    void load(null);
  }, [load]);

  // New screenshots appear at the top; deleted ones disappear, from this tab or another.
  useEffect(() => live.onMessage((m) => {
    if (m.t !== "screenshot" || m.deviceId !== device?.id) return;
    if (m.action === "created") {
      const shot = m.screenshot;
      if (range.from !== undefined && (shot.takenAt < range.from || shot.takenAt >= range.to!)) return;
      setItems((old) => (old.some((o) => o.id === shot.id) ? old : [shot, ...old]));
    } else {
      setItems((old) => old.filter((o) => o.id !== m.id));
    }
  }), [device?.id, range.from, range.to]);

  const remove = async (shot: ScreenshotInfo) => {
    setBusyDelete(true);
    try {
      await api.delete(`/api/screenshots/${encodeURIComponent(shot.id)}`);
      setItems((old) => old.filter((o) => o.id !== shot.id));
      setOpen(null);
      toast.good("Screenshot deleted.");
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setBusyDelete(false);
      setDeleting(null);
    }
  };

  // Group by local day for the headings.
  const groups: Array<{ day: string; items: Array<{ shot: ScreenshotInfo; index: number }> }> = [];
  items.forEach((shot, index) => {
    const label = formatDate(shot.takenAt);
    const last = groups[groups.length - 1];
    if (last && last.day === label) last.items.push({ shot, index });
    else groups.push({ day: label, items: [{ shot, index }] });
  });

  return (
    <div>
      <PageHeader title="Screenshots"
        hint={`${settings.autoScreenshots ? `Automatic every ${intervalLabel(settings.screenshotIntervalSec)}` : "Automatic screenshots are off"} · kept ${settings.screenshotRetentionDays} days`}
        actions={
          <>
            <Input type="date" aria-label="Show one day" className="h-9 w-auto" value={day} max={toLocalInput(Date.now()).slice(0, 10)} onChange={(e) => setDay(e.target.value)} />
            {day && <Button variant="ghost" onClick={() => setDay("")}>All days</Button>}
            <Button variant="primary" icon={<Camera size={16} />} busy={sending.screenshot || busyScreenshot !== null}
              disabled={!canSend} title={canSend ? undefined : "The game is not connected."} onClick={() => void send("screenshot")}>
              Take one now
            </Button>
          </>
        } />
      {busyScreenshot && (
        <p className="mb-3 flex items-center gap-2 text-[13px] text-fg-2"><Spinner size={14} /> Waiting for the game to take and upload the screenshot…</p>
      )}
      {error ? <Card><Empty title="Could not load the screenshots">{error}</Empty></Card>
        : items.length === 0 && loading ? <div className="flex h-60 items-center justify-center text-fg-3"><Spinner /></div>
        : items.length === 0 ? <Card><Empty title={day ? "No screenshots on this day" : "No screenshots yet"} icon={<Camera size={22} />}>
            {day ? "Pick another day." : "They appear here once the game sends one, automatically or when you take one."}</Empty></Card>
        : (
          <div className="space-y-5">
            {groups.map((group) => (
              <section key={group.day}>
                <h2 className="label-caps mb-2">{group.day}</h2>
                <div className="grid grid-cols-2 gap-2 sm:grid-cols-3 lg:grid-cols-4 2xl:grid-cols-6">
                  {group.items.map(({ shot, index }) => (
                    <button key={shot.id} type="button" onClick={() => setOpen(index)}
                      className="group overflow-hidden rounded-md border border-line bg-card text-left hover:border-line-strong">
                      <ScreenshotImage shot={shot} className="block aspect-video w-full bg-page object-cover transition-opacity group-hover:opacity-90" />
                      <div className="flex items-center justify-between gap-2 px-2.5 py-1.5">
                        <span className="num text-xs text-fg">{formatTime(shot.takenAt)}</span>
                        <span className="truncate text-[11px] text-fg-3">{shot.reason === "manual" ? "Requested" : shot.island ?? "Auto"}</span>
                      </div>
                      {shot.money !== null && <div className="num truncate px-2.5 pb-2 text-[11px] text-fg-2">{formatMoney(shot.money)} this session</div>}
                    </button>
                  ))}
                </div>
              </section>
            ))}
            {next && (
              <div className="flex justify-center"><Button busy={loading} onClick={() => void load(next)}>Load older</Button></div>
            )}
            <p className="text-center text-xs text-fg-3">Newest {timeAgo(items[0]?.takenAt, now + snapshot.clockOffset)}</p>
          </div>
        )}

      <ScreenshotViewer
        shot={open !== null ? items[open] ?? null : null} onClose={() => setOpen(null)}
        onPrev={open !== null && open > 0 ? () => setOpen(open - 1) : undefined}
        onNext={open !== null && open < items.length - 1 ? () => setOpen(open + 1) : undefined}
        onDelete={(shot) => setDeleting(shot)} />
      <ConfirmDialog open={deleting !== null} onClose={() => setDeleting(null)} onConfirm={() => deleting && void remove(deleting)}
        title="Delete this screenshot?" confirmLabel="Delete" danger busy={busyDelete}>
        It is removed from the server for good.
      </ConfirmDialog>
    </div>
  );
}
