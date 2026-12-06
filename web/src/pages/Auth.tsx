import { useState } from "react";
import type { FormEvent } from "react";
import type { LoginResponse } from "@shared/api-types.ts";
import { api, errorText } from "../lib/api.ts";
import { AuthShell } from "../layout/AppShell.tsx";
import { Button } from "../ui/Button.tsx";
import { Field, Input } from "../ui/Fields.tsx";

export function LoginPage({ onDone }: { onDone: (username: string) => void }) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const res = await api.post<LoginResponse>("/api/auth/login", { username, password });
      onDone(res.user.username);
    } catch (e) {
      setError(errorText(e));
      setBusy(false);
    }
  };
  return (
    <AuthShell title="Sign in" hint="Your private World Autofish dashboard.">
      <form onSubmit={submit} className="space-y-3">
        <Field label="Username">{(id) => <Input id={id} autoComplete="username" value={username} onChange={(e) => setUsername(e.target.value)} required autoFocus />}</Field>
        <Field label="Password" error={error}>{(id) => <Input id={id} type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required />}</Field>
        <Button type="submit" variant="primary" size="lg" block busy={busy}>Sign in</Button>
      </form>
    </AuthShell>
  );
}

export function SetupPage({ onDone }: { onDone: (username: string) => void }) {
  const [setupToken, setSetupToken] = useState("");
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [repeat, setRepeat] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const mismatch = repeat !== "" && repeat !== password;
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (password !== repeat) return;
    setBusy(true);
    setError(null);
    try {
      const res = await api.post<LoginResponse>("/api/auth/setup", { setupToken, username, password });
      onDone(res.user.username);
    } catch (e) {
      setError(errorText(e));
      setBusy(false);
    }
  };
  return (
    <AuthShell title="Create the owner account"
      hint="This happens once. Enter the setup token you put in the server's SETUP_TOKEN setting, then choose how you will sign in.">
      <form onSubmit={submit} className="space-y-3">
        <Field label="Setup token">{(id) => <Input id={id} type="password" autoComplete="off" value={setupToken} onChange={(e) => setSetupToken(e.target.value)} required autoFocus />}</Field>
        <Field label="Username">{(id) => <Input id={id} autoComplete="username" value={username} onChange={(e) => setUsername(e.target.value)} required minLength={3} maxLength={32} />}</Field>
        <Field label="Password" hint="At least 10 characters.">{(id) => <Input id={id} type="password" autoComplete="new-password" value={password} onChange={(e) => setPassword(e.target.value)} required minLength={10} />}</Field>
        <Field label="Password again" error={mismatch ? "The two passwords differ." : error}>{(id) => <Input id={id} type="password" autoComplete="new-password" value={repeat} onChange={(e) => setRepeat(e.target.value)} required />}</Field>
        <Button type="submit" variant="primary" size="lg" block busy={busy} disabled={mismatch}>Create account</Button>
      </form>
    </AuthShell>
  );
}
