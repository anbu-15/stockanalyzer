const rawBase = (import.meta.env.VITE_API_BASE_URL as string | undefined) ?? '';
export const API_BASE = rawBase.replace(/\/+$/, '');

const TOKEN_KEY = 'livetrade-session-token';

export function getStoredToken(): string | null {
  try {
    return window.localStorage.getItem(TOKEN_KEY);
  } catch {
    return null;
  }
}

export function setStoredToken(token: string | null) {
  try {
    if (token) window.localStorage.setItem(TOKEN_KEY, token);
    else window.localStorage.removeItem(TOKEN_KEY);
  } catch {}
}

export function apiUrl(path: string): string {
  return `${API_BASE}${path}`;
}

export function wsEndpointUrl(): string {
  const token = getStoredToken();
  const base = `${API_BASE}/ws`;
  return token ? `${base}?token=${encodeURIComponent(token)}` : base;
}

export async function apiFetch(path: string, init: RequestInit = {}): Promise<Response> {
  const headers = new Headers(init.headers);
  const token = getStoredToken();
  if (token && !headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${token}`);
  }
  return fetch(apiUrl(path), {
    ...init,
    headers,
    credentials: 'include',
  });
}
