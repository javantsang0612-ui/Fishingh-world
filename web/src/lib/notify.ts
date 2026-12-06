import type { ActivityItem, Settings } from "@shared/api-types.ts";

/**
 * Browser notifications for activity lines, as chosen per kind in the settings. Each kind has its
 * own cooldown, so a burst of the same event shows once. Only lines that arrive while the page is
 * open are notified; nothing old is replayed after a reconnect.
 */
const lastShown = new Map<string, number>();
const seen = new Set<string>();

export function notificationsSupported(): boolean {
  return typeof window !== "undefined" && "Notification" in window;
}

export function notificationPermission(): NotificationPermission | "unsupported" {
  return notificationsSupported() ? Notification.permission : "unsupported";
}

export async function askNotificationPermission(): Promise<NotificationPermission | "unsupported"> {
  if (!notificationsSupported()) return "unsupported";
  if (Notification.permission !== "default") return Notification.permission;
  return Notification.requestPermission();
}

export function notifyActivity(items: ActivityItem[], settings: Settings | null): void {
  if (!settings || notificationPermission() !== "granted") return;
  const now = Date.now();
  for (const item of items) {
    if (seen.has(item.id)) continue;
    seen.add(item.id);
    // Lines from before the page opened are history, not news.
    if (now - item.ts > 2 * 60_000) continue;
    const rule = (settings.notifications.kinds as Record<string, { browser: boolean; cooldownSec: number }>)[item.kind];
    if (!rule?.browser) continue;
    const last = lastShown.get(item.kind) ?? 0;
    if (now - last < rule.cooldownSec * 1000) continue;
    lastShown.set(item.kind, now);
    try {
      new Notification("World Autofish", { body: item.text, tag: item.kind, icon: "/favicon.svg" });
    } catch {
      // Some phones only allow notifications from a service worker: nothing to do then.
    }
  }
  if (seen.size > 2000) seen.clear();
}
