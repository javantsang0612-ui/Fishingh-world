import { lazy, Suspense, useCallback, useEffect, useState } from "react";
import { Navigate, Route, Routes } from "react-router-dom";
import type { MeResponse } from "@shared/api-types.ts";
import { api, setSignedOutHandler } from "./lib/api.ts";
import { live, useLive } from "./lib/live.ts";
import { deviceStatus } from "./lib/status.ts";
import { formatFull, timeAgo } from "./lib/format.ts";
import { notifyActivity } from "./lib/notify.ts";
import { useNow } from "./lib/useApi.ts";
import { AppShell } from "./layout/AppShell.tsx";
import { Banner } from "./ui/Card.tsx";
import { Spinner } from "./ui/Spinner.tsx";
import { Button } from "./ui/Button.tsx";
import { LoginPage, SetupPage } from "./pages/Auth.tsx";
import { OverviewPage } from "./pages/Overview.tsx";

// The heavier pages load when first opened, so the overview appears quickly on a phone.
const ControlPage = lazy(() => import("./pages/Control.tsx"));
const AnalyticsPage = lazy(() => import("./pages/Analytics.tsx"));
const SessionsPage = lazy(() => import("./pages/Sessions.tsx"));
const ScreenshotsPage = lazy(() => import("./pages/Screenshots.tsx"));
const ChatPage = lazy(() => import("./pages/Chat.tsx"));
const ActivityPage = lazy(() => import("./pages/Activity.tsx"));
const SettingsPage = lazy(() => import("./pages/Settings.tsx"));

type Auth = { phase: "loading" } | { phase: "error"; message: string } | { phase: "setup" } | { phase: "login" } | { phase: "in"; username: string };

export function App() {
  const [auth, setAuth] = useState<Auth>({ phase: "loading" });

  const check = useCallback(async () => {
    try {
      const me = await api.get<MeResponse>("/api/auth/me");
      if (me.setupNeeded) setAuth({ phase: "setup" });
      else if (!me.user) setAuth({ phase: "login" });
      else setAuth({ phase: "in", username: me.user.username });
    } catch (error) {
      setAuth({ phase: "error", message: (error as Error).message });
    }
  }, []);

  useEffect(() => {
    void check();
  }, [check]);

  useEffect(() => {
    const signedOut = () => {
      live.stop("signed_out");
      setAuth({ phase: "login" });
    };
    setSignedOutHandler(signedOut);
    return () => setSignedOutHandler(null);
  }, []);

  if (auth.phase === "loading") {
    return <div className="flex min-h-dvh items-center justify-center text-fg-3"><Spinner size={22} label="Loading" /></div>;
  }
  if (auth.phase === "error") {
    return (
      <div className="flex min-h-dvh flex-col items-center justify-center gap-3 px-6 text-center">
        <p className="text-sm text-fg">The server could not be reached.</p>
        <p className="text-[13px] text-fg-2">{auth.message}</p>
        <Button onClick={() => { setAuth({ phase: "loading" }); void check(); }}>Try again</Button>
      </div>
    );
  }
  if (auth.phase === "setup") return <SetupPage onDone={(username) => setAuth({ phase: "in", username })} />;
  if (auth.phase === "login") return <LoginPage onDone={(username) => setAuth({ phase: "in", username })} />;
  return <SignedIn onSignOut={() => setAuth({ phase: "login" })} />;
}

function SignedIn({ onSignOut }: { onSignOut: () => void }) {
  const snapshot = useLive();
  const now = useNow(1000);

  useEffect(() => {
    live.start(onSignOut);
    return () => live.stop();
  }, [onSignOut]);

  // Browser notifications for new activity, as chosen in the settings.
  useEffect(() => live.onMessage((message) => {
    if (message.t === "activity") notifyActivity(message.items, live.getSnapshot().overview?.settings ?? null);
  }), []);

  const signOut = async () => {
    try {
      await api.post("/api/auth/logout");
    } finally {
      live.stop("signed_out");
      onSignOut();
    }
  };

  const overview = snapshot.overview;
  const status = deviceStatus(snapshot.link, overview?.device ?? null, overview?.state ?? null, overview?.stateAt ?? null);
  const serverNow = now + snapshot.clockOffset;
  let detail: string | undefined;
  if (overview?.device) {
    detail = overview.device.online
      ? `${overview.device.name} · updated ${timeAgo(overview.stateAt, serverNow)}`
      : `${overview.device.name} · last seen ${timeAgo(overview.device.lastSeenAt, serverNow)}`;
  }

  let banner = null;
  if (snapshot.link === "reconnecting" || (snapshot.link === "connecting" && overview)) {
    const wait = snapshot.retryAt ? Math.max(0, Math.ceil((snapshot.retryAt - now) / 1000)) : 0;
    banner = (
      <Banner tone="warning" title="Connection to the server lost"
        actions={<Button size="sm" onClick={() => live.reconnectNow()}>Reconnect now</Button>}>
        Showing the last figures received{snapshot.linkLostAt ? ` (${timeAgo(snapshot.linkLostAt, now)})` : ""}. {wait > 0 ? `Trying again in ${wait} s.` : "Trying again…"}
      </Banner>
    );
  } else if (status.level === "device_offline") {
    banner = (
      <Banner tone="critical" title="The game is offline">
        {status.explain} Last update {overview?.device?.lastSeenAt ? `${timeAgo(overview.device.lastSeenAt, serverNow)} (${formatFull(overview.device.lastSeenAt)})` : "never"}.
      </Banner>
    );
  }

  if (!overview) {
    return (
      <AppShell status={{ tone: status.tone, label: status.label }} onSignOut={signOut}>
        <div className="flex h-[60dvh] items-center justify-center text-fg-3"><Spinner size={22} label="Connecting" /></div>
      </AppShell>
    );
  }

  return (
    <AppShell status={{ tone: status.tone, label: status.label, detail, live: status.level === "running" }} banner={banner} onSignOut={signOut}>
      <Suspense fallback={<div className="flex h-64 items-center justify-center text-fg-3"><Spinner label="Loading" /></div>}>
        <Routes>
          <Route path="/" element={<OverviewPage />} />
          <Route path="/control" element={<ControlPage />} />
          <Route path="/analytics" element={<AnalyticsPage />} />
          <Route path="/sessions" element={<SessionsPage />} />
          <Route path="/sessions/:id" element={<SessionsPage />} />
          <Route path="/screenshots" element={<ScreenshotsPage />} />
          <Route path="/chat" element={<ChatPage />} />
          <Route path="/activity" element={<ActivityPage />} />
          <Route path="/settings" element={<SettingsPage />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </Suspense>
    </AppShell>
  );
}
