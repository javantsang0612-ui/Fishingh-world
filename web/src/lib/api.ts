import { CSRF_HEADER } from "@shared/api-types.ts";
import type { ApiError as ApiErrorBody } from "@shared/api-types.ts";

/** An answer with a 4xx or 5xx status, with the backend's own words. */
export class ApiError extends Error {
  readonly status: number;
  readonly needsConfirmation: boolean;
  readonly retryAfterSec: number | null;
  constructor(status: number, body: Partial<ApiErrorBody> | null, fallback: string) {
    super(body?.error || fallback);
    this.status = status;
    this.needsConfirmation = body?.needsConfirmation === true;
    this.retryAfterSec = typeof body?.retryAfterSec === "number" ? body.retryAfterSec : null;
  }
}

/** Called when any request finds the sign-in gone, so the app can show the sign-in page. */
let onSignedOut: (() => void) | null = null;
export function setSignedOutHandler(handler: (() => void) | null): void {
  onSignedOut = handler;
}

type Query = Record<string, string | number | boolean | null | undefined | string[]>;

/** "/api/x" plus the query string, leaving out empty values. */
export function apiUrl(path: string, query?: Query): string {
  if (!query) return path;
  const params = new URLSearchParams();
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null || value === "") continue;
    params.set(key, Array.isArray(value) ? value.join(",") : String(value));
  }
  const text = params.toString();
  return text ? `${path}?${text}` : path;
}

async function request<T>(method: string, path: string, body?: unknown, query?: Query, signal?: AbortSignal): Promise<T> {
  let response: Response;
  try {
    response = await fetch(apiUrl(path, query), {
      method,
      credentials: "same-origin",
      cache: "no-store",
      signal,
      headers: {
        Accept: "application/json",
        [CSRF_HEADER.name]: CSRF_HEADER.value,
        ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
      },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  } catch (error) {
    if ((error as Error).name === "AbortError") throw error;
    throw new ApiError(0, null, "The server cannot be reached. Check your connection.");
  }
  const text = await response.text();
  let data: unknown = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = null;
    }
  }
  if (!response.ok) {
    const error = new ApiError(response.status, data as Partial<ApiErrorBody> | null, `The server answered ${response.status}.`);
    if (response.status === 401 && !path.startsWith("/api/auth/")) onSignedOut?.();
    throw error;
  }
  return data as T;
}

export const api = {
  get: <T>(path: string, query?: Query, signal?: AbortSignal) => request<T>("GET", path, undefined, query, signal),
  post: <T>(path: string, body?: unknown) => request<T>("POST", path, body ?? {}),
  put: <T>(path: string, body: unknown) => request<T>("PUT", path, body),
  patch: <T>(path: string, body: unknown) => request<T>("PATCH", path, body),
  delete: <T>(path: string) => request<T>("DELETE", path),
};

/** A short sentence for any error, for toasts and inline messages. */
export function errorText(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 429 && error.retryAfterSec) return `${error.message} Try again in ${error.retryAfterSec} s.`;
    return error.message;
  }
  if (error instanceof Error) return error.message;
  return "Something went wrong.";
}
