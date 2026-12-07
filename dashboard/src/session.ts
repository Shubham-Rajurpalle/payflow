// The login session in the browser: where the two tokens live, and why there.
//
// Access token (JWT, 15 minutes): kept ONLY in this module's memory. A page reload
// loses it, and that is fine: we get a new one with the refresh token. Nothing
// long-lived that can call the API sits in storage a script could read later.
//
// Refresh token (14 days, rotated on every use): kept in localStorage so the login
// survives a reload. The trade-off: JavaScript can read localStorage, so a
// cross-site-scripting bug could steal it. An HttpOnly cookie would hide it from
// scripts, but the dashboard and the API are deployed on different sites, where
// browsers block such "third-party" cookies, and cookies bring CSRF back. Rotation
// with reuse detection (see AuthService.refresh on the backend) limits the damage:
// a stolen token works at most until the real user's next refresh.

import { useSyncExternalStore } from 'react'

const REFRESH_KEY = 'payforge.refreshToken'

let accessToken: string | null = null
const listeners = new Set<() => void>()

function notify() {
  listeners.forEach((listener) => listener())
}

export function getAccessToken(): string | null {
  return accessToken
}

export function getRefreshToken(): string | null {
  return localStorage.getItem(REFRESH_KEY)
}

export function saveSession(tokens: { accessToken: string; refreshToken: string }) {
  accessToken = tokens.accessToken
  localStorage.setItem(REFRESH_KEY, tokens.refreshToken)
  notify()
}

export function clearSession() {
  accessToken = null
  localStorage.removeItem(REFRESH_KEY)
  notify()
}

function subscribe(listener: () => void) {
  listeners.add(listener)
  // Another tab logged in or out: follow it.
  window.addEventListener('storage', listener)
  return () => {
    listeners.delete(listener)
    window.removeEventListener('storage', listener)
  }
}

/** True while a refresh token is held. Components re-render when it changes. */
export function useLoggedIn(): boolean {
  return useSyncExternalStore(subscribe, () => getRefreshToken() !== null)
}
