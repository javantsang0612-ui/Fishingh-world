import { useEffect, useMemo, useState } from "react";
import { Bell, Copy, KeyRound, Link2, Pencil, ShieldOff } from "lucide-react";
import { ACTIVITY_KINDS } from "@shared/api-types.ts";
import type {
  ActivityKind, DeviceInfo, DeviceResponse, DevicesResponse, NotificationKindSettings, PairingCodeResponse, Settings, SettingsResponse, SettingsUpdate,
} from "@shared/api-types.ts";
import { api, errorText } from "../lib/api.ts";
import { live, useLive } from "../lib/live.ts";
import { useApi, useNow } from "../lib/useApi.ts";
import { parseDecimal } from "../lib/decimal.ts";
import { formatDuration, formatExact, formatFull, formatMoney, localTimeZone, timeAgo } from "../lib/format.ts";
import { askNotificationPermission, notificationPermission } from "../lib/notify.ts";
import { Card, Empty, PageHeader } from "../ui/Card.tsx";
import { Button } from "../ui/Button.tsx";
import { Field, Input, Select, Switch, Textarea } from "../ui/Fields.tsx";
import { ConfirmDialog, Dialog } from "../ui/Dialog.tsx";
import { StatusPill } from "../ui/StatusPill.tsx";
import { Spinner } from "../ui/Spinner.tsx";
import { useToast } from "../ui/Toast.tsx";
import { ACTIVITY_KIND_LABEL } from "../features/activity.tsx";
import { IntervalPicker, intervalLabel } from "../features/screenshotInterval.tsx";

/** Saves part of the settings and reports the outcome. */
function useSave() {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const save = async (update: SettingsUpdate, done = "Saved."): Promise<Settings | null> => {
    setBusy(true);
    try {
      const res = await api.put<SettingsResponse>("/api/settings", update);
      toast.good(done);
      return res.settings;
    } catch (e) {
      toast.error(errorText(e));
      return null;
    } finally {
      setBusy(false);
    }
  };
  return { busy, save };
}

export default function SettingsPage() {
  const settings = useLive().overview!.settings;
  return (
    <div>
      <PageHeader title="Settings" hint="Changes apply at once; those the mod needs are sent to the game." />
      <div className="grid gap-3 xl:grid-cols-2">
        <EarningsSettings settings={settings} />
        <DevicesSettings />
        <ScreenshotSettings settings={settings} />
        <ChatSettings settings={settings} />
        <NotificationSettings settings={settings} />
        <div className="space-y-3">
          <TimeSettings settings={settings} />
          <AccountSettings />
        </div>
      </div>
    </div>
  );
}

function SaveRow({ busy, dirty, onSave, onReset }: { busy: boolean; dirty: boolean; onSave: () => void; onReset: () => void }) {
  return (
    <div className="mt-4 flex justify-end gap-2 border-t border-line pt-3">
      <Button variant="ghost" disabled={!dirty || busy} onClick={onReset}>Undo</Button>
      <Button variant="primary" disabled={!dirty} busy={busy} onClick={onSave}>Save</Button>
    </div>
  );
}

function EarningsSettings({ settings }: { settings: Settings }) {
  const { busy, save } = useSave();
  const [rate, setRate] = useState(settings.tokenRate);
  const [source, setSource] = useState(settings.earningsSource);
  const [moneyLabel, setMoneyLabel] = useState(settings.moneyLabel);
  const [tokenLabel, setTokenLabel] = useState(settings.tokenLabel);
  const reset = () => { setRate(settings.tokenRate); setSource(settings.earningsSource); setMoneyLabel(settings.moneyLabel); setTokenLabel(settings.tokenLabel); };
  // Only this card's own stored values re-base it: a reconnect or another card's save leaves unsaved input alone.
  useEffect(reset, [settings.tokenRate, settings.earningsSource, settings.moneyLabel, settings.tokenLabel]); // eslint-disable-line react-hooks/exhaustive-deps
  const cleanRate = rate.replace(/[,_\s]/g, "");
  const rateOk = parseDecimal(cleanRate) !== null && !cleanRate.startsWith("-");
  const dirty = cleanRate !== settings.tokenRate || source !== settings.earningsSource || moneyLabel !== settings.moneyLabel || tokenLabel !== settings.tokenLabel;
  const state = useLive().overview?.state;
  const board = state?.scoreboard;
  return (
    <Card title="Earnings" hint="How earnings are read and what a token is worth.">
      <div className="space-y-3">
        <Field label="Value of one token, in money" error={!rateOk ? "A number such as 1000000 or 2.5." : undefined}
          hint={rateOk ? `Combined = money + tokens × ${formatExact(cleanRate)}. Changing it never changes the stored figures.` : undefined}>
          {(id) => <Input id={id} inputMode="decimal" value={rate} onChange={(e) => setRate(e.target.value)} />}
        </Field>
        <Field label="Read earnings from" hint="The scoreboard is the default. Chat reads the server's “+$…” and “Sold … fish for …” lines instead.">
          {(id) => (
            <Select id={id} value={source} onChange={(e) => setSource(e.target.value as Settings["earningsSource"])}>
              <option value="scoreboard">Scoreboard sidebar</option>
              <option value="chat">Chat messages</option>
            </Select>
          )}
        </Field>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label="Money line label" hint="Text on the scoreboard line with money.">{(id) => <Input id={id} value={moneyLabel} maxLength={64} onChange={(e) => setMoneyLabel(e.target.value)} />}</Field>
          <Field label="Token line label" hint="Text on the line with tokens.">{(id) => <Input id={id} value={tokenLabel} maxLength={64} onChange={(e) => setTokenLabel(e.target.value)} />}</Field>
        </div>
        {board && (
          <div className="rounded-md border border-line bg-page p-3">
            <div className="label-caps mb-1.5">Scoreboard the game sees now</div>
            {board.lines && board.lines.length > 0 ? (
              <ul className="space-y-0.5 font-mono text-xs text-fg-2">
                {board.title && <li className="font-semibold text-fg">{board.title}</li>}
                {board.lines.map((line, i) => (
                  <li key={i} className={line === board.moneyLine || line === board.tokenLine ? "text-accent" : ""}>{line}</li>
                ))}
              </ul>
            ) : <p className="text-xs text-fg-3">No sidebar is shown in the game right now.</p>}
            <p className="mt-2 text-xs text-fg-2">
              Money: <span className="num text-fg">{board.money ? formatMoney(board.money) : "not found"}</span> · Tokens: <span className="num text-fg">{board.tokens ? formatExact(board.tokens) : "not found"}</span>
            </p>
          </div>
        )}
      </div>
      <SaveRow busy={busy} dirty={dirty && rateOk} onReset={reset}
        onSave={() => void save({ tokenRate: cleanRate, earningsSource: source, moneyLabel: moneyLabel.trim(), tokenLabel: tokenLabel.trim() })} />
    </Card>
  );
}

function ScreenshotSettings({ settings }: { settings: Settings }) {
  const { busy, save } = useSave();
  const [auto, setAuto] = useState(settings.autoScreenshots);
  const [interval, setInterval] = useState(settings.screenshotIntervalSec);
  const [retention, setRetention] = useState(String(settings.screenshotRetentionDays));
  const reset = () => { setAuto(settings.autoScreenshots); setInterval(settings.screenshotIntervalSec); setRetention(String(settings.screenshotRetentionDays)); };
  useEffect(reset, [settings.autoScreenshots, settings.screenshotIntervalSec, settings.screenshotRetentionDays]); // eslint-disable-line react-hooks/exhaustive-deps
  const days = Number(retention);
  const ok = /^\d+$/.test(retention) && days >= 1 && days <= 365;
  const dirty = auto !== settings.autoScreenshots || interval !== settings.screenshotIntervalSec || days !== settings.screenshotRetentionDays;
  return (
    <Card title="Screenshots" hint="Only the game's own picture is captured, never the desktop.">
      <Switch checked={auto} onChange={setAuto} label="Automatic screenshots" hint={`Every ${intervalLabel(interval)} while the game is on the server.`} />
      <div className="mt-2"><IntervalPicker key={settings.screenshotIntervalSec} valueSec={interval} onChange={setInterval} /></div>
      <Field className="mt-3" label="Keep screenshots for (days)" error={!ok ? "1 to 365 days." : undefined} hint="Older ones are deleted automatically.">
        {(id) => <Input id={id} inputMode="numeric" value={retention} onChange={(e) => setRetention(e.target.value)} />}
      </Field>
      <SaveRow busy={busy} dirty={dirty && ok} onReset={reset}
        onSave={() => void save({ autoScreenshots: auto, screenshotIntervalSec: interval, screenshotRetentionDays: days })} />
    </Card>
  );
}

function ChatSettings({ settings }: { settings: Settings }) {
  const { busy, save } = useSave();
  const [forward, setForward] = useState(settings.forwardChat);
  const [allowAny, setAllowAny] = useState(settings.allowAnyCommand);
  const [allowed, setAllowed] = useState(settings.allowedCommands.join(", "));
  const [dangerous, setDangerous] = useState(settings.dangerousCommands.join(", "));
  const [chatDays, setChatDays] = useState(String(settings.chatRetentionDays));
  const [activityDays, setActivityDays] = useState(String(settings.activityRetentionDays));
  const [confirmAny, setConfirmAny] = useState(false);
  const reset = () => {
    setForward(settings.forwardChat); setAllowAny(settings.allowAnyCommand); setAllowed(settings.allowedCommands.join(", "));
    setDangerous(settings.dangerousCommands.join(", ")); setChatDays(String(settings.chatRetentionDays)); setActivityDays(String(settings.activityRetentionDays));
  };
  useEffect(reset, [
    settings.forwardChat, settings.allowAnyCommand, settings.allowedCommands.join(","), settings.dangerousCommands.join(","),
    settings.chatRetentionDays, settings.activityRetentionDays,
  ]); // eslint-disable-line react-hooks/exhaustive-deps
  const list = (text: string) => text.split(/[,\n]/).map((s) => s.trim().replace(/^\/+/, "").toLowerCase()).filter(Boolean);
  const daysOk = (t: string, max: number) => /^\d+$/.test(t) && Number(t) >= 1 && Number(t) <= max;
  const ok = daysOk(chatDays, 365) && daysOk(activityDays, 3650);
  const same = (a: string[], b: string[]) => a.join(",") === b.join(",");
  const dirty = forward !== settings.forwardChat || allowAny !== settings.allowAnyCommand || !same(list(allowed), settings.allowedCommands)
    || !same(list(dangerous), settings.dangerousCommands) || Number(chatDays) !== settings.chatRetentionDays || Number(activityDays) !== settings.activityRetentionDays;
  return (
    <Card title="Chat and commands" hint="What reaches the chat page, and which server commands may be sent from it.">
      <Switch checked={forward} onChange={setForward} label="Forward the game's chat" hint="Off: no chat lines leave the game." />
      <Switch checked={allowAny} onChange={(on) => (on ? setConfirmAny(true) : setAllowAny(false))} label="Allow any server command"
        hint="Off: only the commands listed below can be sent." />
      <div className="mt-2 space-y-3">
        <Field label="Allowed commands" hint="First word of each, without the slash, separated by commas.">
          {(id) => <Textarea id={id} rows={2} value={allowed} disabled={allowAny} onChange={(e) => setAllowed(e.target.value)} className="font-mono text-[13px]" />}
        </Field>
        <Field label="Commands that need a confirmation" hint="Any command starting with one of these asks before it is sent.">
          {(id) => <Textarea id={id} rows={2} value={dangerous} onChange={(e) => setDangerous(e.target.value)} className="font-mono text-[13px]" />}
        </Field>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label="Keep chat for (days)" error={!daysOk(chatDays, 365) ? "1 to 365." : undefined}>{(id) => <Input id={id} inputMode="numeric" value={chatDays} onChange={(e) => setChatDays(e.target.value)} />}</Field>
          <Field label="Keep activity for (days)" error={!daysOk(activityDays, 3650) ? "1 to 3650." : undefined}>{(id) => <Input id={id} inputMode="numeric" value={activityDays} onChange={(e) => setActivityDays(e.target.value)} />}</Field>
        </div>
      </div>
      <SaveRow busy={busy} dirty={dirty && ok} onReset={reset}
        onSave={() => void save({
          forwardChat: forward, allowAnyCommand: allowAny, allowedCommands: list(allowed), dangerousCommands: list(dangerous),
          chatRetentionDays: Number(chatDays), activityRetentionDays: Number(activityDays),
        })} />
      <ConfirmDialog open={confirmAny} onClose={() => setConfirmAny(false)} title="Allow every server command?" confirmLabel="Allow all" danger
        onConfirm={() => { setAllowAny(true); setConfirmAny(false); }}>
        Anyone signed in to this dashboard could then send any command as your Minecraft account. Commands on the confirmation list still ask first.
      </ConfirmDialog>
    </Card>
  );
}

function NotificationSettings({ settings }: { settings: Settings }) {
  const toast = useToast();
  const { busy, save } = useSave();
  const [kinds, setKinds] = useState(settings.notifications.kinds);
  const [webhook, setWebhook] = useState("");
  const [permission, setPermission] = useState(notificationPermission());
  const [testing, setTesting] = useState(false);
  const storedKinds = JSON.stringify(settings.notifications.kinds);
  useEffect(() => setKinds(settings.notifications.kinds), [storedKinds]); // eslint-disable-line react-hooks/exhaustive-deps
  const dirty = JSON.stringify(kinds) !== storedKinds;
  const set = (kind: ActivityKind, patch: Partial<NotificationKindSettings>) => setKinds((old) => ({ ...old, [kind]: { ...old[kind], ...patch } }));
  const test = async () => {
    setTesting(true);
    try {
      await api.post("/api/settings/discord-test");
      toast.good("Test message sent to Discord.");
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setTesting(false);
    }
  };
  return (
    <Card title="Notifications" hint="Choose which events notify, where, and how often at most.">
      <div className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-line bg-page px-3 py-2">
          <span className="text-[13px] text-fg-2">
            <Bell size={14} className="mr-1.5 inline" />
            Browser notifications: {permission === "granted" ? "allowed on this device" : permission === "denied" ? "blocked in this browser's settings" : permission === "unsupported" ? "not supported here" : "not allowed yet"}
          </span>
          {permission === "default" && <Button size="sm" onClick={() => void askNotificationPermission().then(setPermission)}>Allow</Button>}
        </div>
        <Field label="Discord webhook" hint={settings.notifications.discordWebhookSet ? `Stored: ${settings.notifications.discordWebhookMasked}. Enter a new one to replace it.` : "Server settings → Integrations → Webhooks → Copy URL."}>
          {(id) => (
            <div className="flex gap-2">
              <Input id={id} type="url" autoComplete="off" placeholder="https://discord.com/api/webhooks/…" value={webhook} onChange={(e) => setWebhook(e.target.value)} />
              <Button disabled={!webhook.trim()} busy={busy} onClick={() => void save({ notifications: { discordWebhookUrl: webhook.trim() } }, "Webhook saved.").then((s) => s && setWebhook(""))}>Save</Button>
            </div>
          )}
        </Field>
        {settings.notifications.discordWebhookSet && (
          <div className="flex gap-2">
            <Button size="sm" busy={testing} onClick={() => void test()}>Send a test</Button>
            <Button size="sm" variant="danger" onClick={() => void save({ notifications: { discordWebhookUrl: null } }, "Webhook removed.")}>Remove webhook</Button>
          </div>
        )}
      </div>
      <div className="-mx-4 mt-4 overflow-x-auto border-t border-line">
        <table className="w-full min-w-[420px] border-collapse text-[13px]">
          <thead>
            <tr className="text-left text-xs text-fg-3">
              <th className="border-b border-line px-4 py-2 font-medium">Event</th>
              <th className="border-b border-line px-2 py-2 text-center font-medium">Browser</th>
              <th className="border-b border-line px-2 py-2 text-center font-medium">Discord</th>
              <th className="border-b border-line px-4 py-2 text-right font-medium">At most every</th>
            </tr>
          </thead>
          <tbody>
            {ACTIVITY_KINDS.map((kind) => {
              const k = kinds[kind];
              if (!k) return null;
              return (
                <tr key={kind}>
                  <td className="border-b border-line/60 px-4 py-1.5 text-fg">{ACTIVITY_KIND_LABEL[kind] ?? kind}</td>
                  <td className="border-b border-line/60 px-2 py-1.5 text-center">
                    <input type="checkbox" className="size-4 accent-[var(--color-accent)]" checked={k.browser} onChange={(e) => set(kind, { browser: e.target.checked })} aria-label={`Browser notification for ${ACTIVITY_KIND_LABEL[kind]}`} />
                  </td>
                  <td className="border-b border-line/60 px-2 py-1.5 text-center">
                    <input type="checkbox" className="size-4 accent-[var(--color-accent)]" checked={k.discord} onChange={(e) => set(kind, { discord: e.target.checked })} aria-label={`Discord notification for ${ACTIVITY_KIND_LABEL[kind]}`} />
                  </td>
                  <td className="border-b border-line/60 px-4 py-1.5 text-right">
                    <Select aria-label={`Cooldown for ${ACTIVITY_KIND_LABEL[kind]}`} className="ml-auto h-8 w-28 text-xs" value={String(k.cooldownSec)}
                      onChange={(e) => set(kind, { cooldownSec: Number(e.target.value) })}>
                      {[0, 60, 300, 900, 1800, 3600, 21600, 86400].concat([k.cooldownSec]).filter((v, i, a) => a.indexOf(v) === i).sort((a, b) => a - b).map((v) => (
                        <option key={v} value={v}>{v === 0 ? "No limit" : formatDuration(v)}</option>
                      ))}
                    </Select>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <SaveRow busy={busy} dirty={dirty} onReset={() => setKinds(settings.notifications.kinds)} onSave={() => void save({ notifications: { kinds } })} />
    </Card>
  );
}

function TimeSettings({ settings }: { settings: Settings }) {
  const { busy, save } = useSave();
  const zones = useMemo(() => {
    try {
      return (Intl as unknown as { supportedValuesOf?: (k: string) => string[] }).supportedValuesOf?.("timeZone") ?? [];
    } catch {
      return [];
    }
  }, []);
  const [tz, setTz] = useState(settings.timezone);
  useEffect(() => setTz(settings.timezone), [settings.timezone]);
  return (
    <Card title="Time zone" hint="Used for days, weeks and months in the charts, and for the times shown.">
      <Field label="Zone" hint={`This browser is in ${localTimeZone()}. Times are stored in UTC either way.`}>
        {(id) => (
          <Select id={id} value={tz} onChange={(e) => setTz(e.target.value)}>
            <option value="browser">Follow this browser</option>
            {(zones.includes("UTC") ? zones : ["UTC", ...zones]).map((z) => <option key={z} value={z}>{z.replace(/_/g, " ")}</option>)}
          </Select>
        )}
      </Field>
      <SaveRow busy={busy} dirty={tz !== settings.timezone} onReset={() => setTz(settings.timezone)}
        onSave={() => void save({ timezone: tz }).then((s) => s && live.applySettings(s))} />
    </Card>
  );
}

function DevicesSettings() {
  const toast = useToast();
  const now = useNow(1000);
  const snapshot = useLive();
  const devices = useApi<DevicesResponse>("devices", (signal) => api.get<DevicesResponse>("/api/devices", undefined, signal));
  const [code, setCode] = useState<PairingCodeResponse | null>(null);
  const [making, setMaking] = useState(false);
  const [renaming, setRenaming] = useState<DeviceInfo | null>(null);
  const [name, setName] = useState("");
  const [revoking, setRevoking] = useState<DeviceInfo | null>(null);
  const [working, setWorking] = useState(false);

  // Device changes (online, renamed, revoked) arrive live.
  useEffect(() => live.onMessage((m) => {
    if (m.t === "device") {
      devices.setData((old) => {
        if (!old) return old;
        const known = old.devices.some((d) => d.id === m.device.id);
        return { devices: known ? old.devices.map((d) => (d.id === m.device.id ? m.device : d)) : [m.device, ...old.devices] };
      });
    }
  }), [devices]);

  const makeCode = async () => {
    setMaking(true);
    try {
      setCode(await api.post<PairingCodeResponse>("/api/devices/pairing-codes"));
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setMaking(false);
    }
  };
  const rename = async () => {
    if (!renaming) return;
    setWorking(true);
    try {
      const res = await api.patch<DeviceResponse>(`/api/devices/${renaming.id}`, { name: name.trim() });
      devices.setData((old) => old && { devices: old.devices.map((d) => (d.id === res.device.id ? res.device : d)) });
      setRenaming(null);
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setWorking(false);
    }
  };
  const revoke = async () => {
    if (!revoking) return;
    setWorking(true);
    try {
      const res = await api.post<DeviceResponse>(`/api/devices/${revoking.id}/revoke`);
      devices.setData((old) => old && { devices: old.devices.map((d) => (d.id === res.device.id ? res.device : d)) });
      toast.good("Access revoked. The game must be paired again to connect.");
      live.reconnectNow();
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setWorking(false);
      setRevoking(null);
    }
  };
  const left = code ? Math.max(0, Math.round((code.expiresAt - (now + snapshot.clockOffset)) / 1000)) : 0;
  // The backend already writes it as XXXX-XXXX.
  const shown = code?.code ?? "";

  return (
    <Card title="Paired games" hint="Each Minecraft install connects with its own revocable key.">
      {devices.error ? <Empty title="Could not load the devices">{devices.error}</Empty>
        : !devices.data ? <div className="flex h-24 items-center justify-center text-fg-3"><Spinner /></div>
        : devices.data.devices.length === 0 ? <p className="text-[13px] text-fg-2">No game is paired yet.</p>
        : (
          <ul className="divide-y divide-line">
            {devices.data.devices.map((d) => (
              <li key={d.id} className="flex flex-wrap items-center gap-x-3 gap-y-1 py-2.5">
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[13px] font-medium text-fg">{d.name}</div>
                  <div className="text-xs text-fg-3">
                    {d.revokedAt ? `Revoked ${formatFull(d.revokedAt)}` : d.online ? "Connected now" : `Last seen ${timeAgo(d.lastSeenAt, now + snapshot.clockOffset)}`}
                    {d.modVersion && ` · mod ${d.modVersion}`} · paired {formatFull(d.createdAt)}
                  </div>
                </div>
                {d.revokedAt ? <StatusPill tone="neutral">Revoked</StatusPill> : (
                  <>
                    <StatusPill tone={d.online ? "good" : "neutral"}>{d.online ? "Online" : "Offline"}</StatusPill>
                    <Button size="sm" variant="ghost" icon={<Pencil size={14} />} onClick={() => { setRenaming(d); setName(d.name); }}>Rename</Button>
                    <Button size="sm" variant="danger" icon={<ShieldOff size={14} />} onClick={() => setRevoking(d)}>Revoke</Button>
                  </>
                )}
              </li>
            ))}
          </ul>
        )}

      <div className="mt-4 rounded-md border border-line bg-page p-3">
        <div className="flex flex-wrap items-center gap-3">
          <div className="min-w-0 flex-1">
            <div className="text-[13px] font-medium text-fg">Pair a game</div>
            <p className="text-xs text-fg-2">In Minecraft open the mod's online settings, enter this site's address and the code below.</p>
          </div>
          <Button icon={<Link2 size={15} />} busy={making} onClick={() => void makeCode()}>{code && left > 0 ? "New code" : "Create pairing code"}</Button>
        </div>
        {code && left > 0 && (
          <div className="mt-3 flex flex-wrap items-center gap-3">
            <code className="num rounded-md border border-line-strong bg-card px-3 py-1.5 font-mono text-xl font-semibold tracking-[0.2em] text-fg">{shown}</code>
            <Button size="sm" variant="ghost" icon={<Copy size={14} />} onClick={() => void navigator.clipboard?.writeText(code.code).then(() => toast.good("Copied."))}>Copy</Button>
            <span className="num text-xs text-fg-2">Works once, for {Math.floor(left / 60)}:{String(left % 60).padStart(2, "0")} more</span>
          </div>
        )}
        {code && left === 0 && <p className="mt-2 text-xs text-warning">That code has expired. Create a new one.</p>}
        <p className="mt-2 text-xs text-fg-3">Site address for the mod: <span className="font-mono text-fg-2">{location.origin}</span></p>
      </div>

      <Dialog open={renaming !== null} onClose={() => setRenaming(null)} title="Rename the game" size="sm"
        footer={<><Button variant="ghost" onClick={() => setRenaming(null)}>Cancel</Button><Button variant="primary" busy={working} disabled={!name.trim()} onClick={() => void rename()}>Save</Button></>}>
        <Field label="Name">{(id) => <Input id={id} value={name} maxLength={64} onChange={(e) => setName(e.target.value)} onKeyDown={(e) => e.key === "Enter" && void rename()} data-autofocus />}</Field>
      </Dialog>
      <ConfirmDialog open={revoking !== null} onClose={() => setRevoking(null)} onConfirm={() => void revoke()} busy={working} danger confirmLabel="Revoke"
        title={`Revoke ${revoking?.name ?? "this game"}?`}>
        Its key stops working at once and it is disconnected. Its history stays. To connect it again, pair it with a new code.
      </ConfirmDialog>
    </Card>
  );
}

function AccountSettings() {
  const toast = useToast();
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [busy, setBusy] = useState(false);
  const [everywhere, setEverywhere] = useState(false);
  const change = async () => {
    setBusy(true);
    try {
      await api.post("/api/auth/password", { currentPassword: current, newPassword: next });
      toast.good("Password changed. Other sign-ins were ended.");
      setCurrent("");
      setNext("");
    } catch (e) {
      toast.error(errorText(e));
    } finally {
      setBusy(false);
    }
  };
  const signOutAll = async () => {
    try {
      await api.post("/api/auth/logout-all");
    } finally {
      location.reload();
    }
  };
  return (
    <Card title="Account" hint="Sign-ins end by themselves after a week without use.">
      <div className="grid gap-3 sm:grid-cols-2">
        <Field label="Current password">{(id) => <Input id={id} type="password" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} />}</Field>
        <Field label="New password" hint="At least 10 characters.">{(id) => <Input id={id} type="password" autoComplete="new-password" value={next} onChange={(e) => setNext(e.target.value)} />}</Field>
      </div>
      <div className="mt-3 flex flex-wrap justify-between gap-2">
        <Button variant="ghost" onClick={() => setEverywhere(true)}>Sign out everywhere</Button>
        <Button variant="primary" icon={<KeyRound size={15} />} busy={busy} disabled={!current || next.length < 10} onClick={() => void change()}>Change password</Button>
      </div>
      <ConfirmDialog open={everywhere} onClose={() => setEverywhere(false)} onConfirm={() => void signOutAll()} title="Sign out everywhere?" confirmLabel="Sign out" danger>
        Every browser signed in to this dashboard, this one included, is signed out. Paired games stay connected.
      </ConfirmDialog>
    </Card>
  );
}

