import { useEffect } from "react";
import { ChevronLeft, ChevronRight, Download, Trash2 } from "lucide-react";
import type { ScreenshotInfo } from "@shared/api-types.ts";
import { formatDuration, formatExact, formatFull, formatMoney, formatAmount } from "../lib/format.ts";
import { activityLabel } from "../lib/status.ts";
import { Dialog } from "../ui/Dialog.tsx";
import { Button } from "../ui/Button.tsx";
import { Row } from "../ui/Card.tsx";

/** The image of a screenshot. Only the signed-in owner can load it (the backend checks the session). */
export function ScreenshotImage({ shot, className, eager = false }: { shot: ScreenshotInfo; className?: string; eager?: boolean }) {
  return (
    <img
      src={shot.imageUrl} alt={`Game screenshot, ${formatFull(shot.takenAt)}`} loading={eager ? "eager" : "lazy"} decoding="async"
      width={shot.width ?? undefined} height={shot.height ?? undefined}
      className={className ?? "block h-auto w-full bg-page object-contain"}
    />
  );
}

/** A screenshot at full size with its details, download and delete; arrows step through the list. */
export function ScreenshotViewer({
  shot, onClose, onPrev, onNext, onDelete,
}: {
  shot: ScreenshotInfo | null; onClose: () => void; onPrev?: () => void; onNext?: () => void; onDelete?: (shot: ScreenshotInfo) => void;
}) {
  useEffect(() => {
    if (!shot) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "ArrowLeft" && onPrev) onPrev();
      if (event.key === "ArrowRight" && onNext) onNext();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [shot, onPrev, onNext]);
  if (!shot) return null;
  return (
    <Dialog
      open onClose={onClose} size="xl" title={formatFull(shot.takenAt)}
      footer={
        <>
          {onPrev && <Button variant="ghost" icon={<ChevronLeft size={16} />} onClick={onPrev} aria-label="Newer screenshot">Newer</Button>}
          {onNext && <Button variant="ghost" onClick={onNext} aria-label="Older screenshot">Older <ChevronRight size={16} /></Button>}
          <span className="flex-1" />
          {onDelete && <Button variant="danger" icon={<Trash2 size={15} />} onClick={() => onDelete(shot)}>Delete</Button>}
          <a href={`${shot.imageUrl}?download=1`} download
            className="inline-flex h-9 items-center gap-2 rounded-md border border-line-strong bg-raised px-3.5 text-sm text-fg hover:bg-hover">
            <Download size={15} /> Download
          </a>
        </>
      }
    >
      <div className="grid gap-4 lg:grid-cols-[1fr_240px]">
        <div className="overflow-hidden rounded-md border border-line bg-page"><ScreenshotImage shot={shot} eager /></div>
        <dl className="divide-y divide-line text-[13px]">
          <Row label="Taken">{formatFull(shot.takenAt)}</Row>
          <Row label="Why">{shot.reason === "manual" ? "Requested" : "Automatic"}</Row>
          <Row label="Status">{shot.status ? activityLabel(shot.status) : "–"}</Row>
          <Row label="Island">{shot.island ?? "–"}</Row>
          <Row label="Session time">{shot.sessionSec !== null ? formatDuration(shot.sessionSec) : "–"}</Row>
          <Row label="Session money" title={shot.money ? formatExact(shot.money) : undefined}>{formatMoney(shot.money)}</Row>
          <Row label="Session tokens" title={shot.tokens ? formatExact(shot.tokens) : undefined}>{formatAmount(shot.tokens)}</Row>
          <Row label="Size">{shot.width && shot.height ? `${shot.width}×${shot.height}` : "–"} · {Math.round(shot.sizeBytes / 1024)} KB</Row>
        </dl>
      </div>
    </Dialog>
  );
}
