import { createContext, useCallback, useContext, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { AlertTriangle, CheckCircle2, Info, X } from "lucide-react";

type ToastTone = "good" | "critical" | "info";
interface ToastItem { id: number; tone: ToastTone; text: string }

interface ToastApi {
  show: (text: string, tone?: ToastTone) => void;
  good: (text: string) => void;
  error: (text: string) => void;
}

const ToastContext = createContext<ToastApi | null>(null);

/** Short confirmations and errors in the corner; they leave by themselves. */
export function ToastProvider({ children }: { children: ReactNode }) {
  const [items, setItems] = useState<ToastItem[]>([]);
  const next = useRef(1);
  const dismiss = useCallback((id: number) => setItems((list) => list.filter((item) => item.id !== id)), []);
  const show = useCallback((text: string, tone: ToastTone = "info") => {
    const id = next.current++;
    setItems((list) => [...list.slice(-3), { id, tone, text }]);
    window.setTimeout(() => dismiss(id), tone === "critical" ? 8000 : 4000);
  }, [dismiss]);
  const api = useMemo<ToastApi>(() => ({
    show, good: (text) => show(text, "good"), error: (text) => show(text, "critical"),
  }), [show]);
  return (
    <ToastContext.Provider value={api}>
      {children}
      <div className="pointer-events-none fixed inset-x-0 bottom-20 z-[60] flex flex-col items-center gap-2 px-3 lg:bottom-4 lg:items-end lg:px-4" aria-live="polite">
        {items.map((item) => (
          <div key={item.id} role={item.tone === "critical" ? "alert" : "status"}
            className="pointer-events-auto flex w-full max-w-sm animate-rise items-start gap-2.5 rounded-md border border-line-strong bg-raised py-2.5 pl-3 pr-2 shadow-xl">
            <span className={item.tone === "good" ? "text-good" : item.tone === "critical" ? "text-critical" : "text-info"}>
              {item.tone === "good" ? <CheckCircle2 size={16} /> : item.tone === "critical" ? <AlertTriangle size={16} /> : <Info size={16} />}
            </span>
            <span className="min-w-0 flex-1 break-words text-[13px] text-fg">{item.text}</span>
            <button type="button" onClick={() => dismiss(item.id)} aria-label="Dismiss"
              className="flex size-6 shrink-0 items-center justify-center rounded-sm text-fg-3 hover:text-fg">
              <X size={14} />
            </button>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
}

export function useToast(): ToastApi {
  const api = useContext(ToastContext);
  if (!api) throw new Error("useToast needs a ToastProvider above it");
  return api;
}
