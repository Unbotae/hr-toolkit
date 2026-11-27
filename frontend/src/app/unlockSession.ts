import { nodeScope } from "../api/workspace-scope";

const WINDOW_ID_KEY = "hr-browser-window-id";
const UNLOCK_TOKEN_KEY = "hr-unlock-token";

function randomWindowId() {
  const bytes = new Uint8Array(16);
  window.crypto.getRandomValues(bytes);
  return Array.from(bytes, (value) => value.toString(16).padStart(2, "0")).join("");
}

export function browserWindowId() {
  const existing = window.sessionStorage.getItem(WINDOW_ID_KEY);
  if (existing) return existing;
  const created = randomWindowId();
  window.sessionStorage.setItem(WINDOW_ID_KEY, created);
  return created;
}

function unlockTokenKey() {
  const scope = nodeScope();
  return scope ? UNLOCK_TOKEN_KEY + scope : UNLOCK_TOKEN_KEY;
}

export function storedUnlockToken() {
  return window.sessionStorage.getItem(unlockTokenKey());
}

export function storeUnlockToken(token: string) {
  window.sessionStorage.setItem(unlockTokenKey(), token);
}

export function clearUnlockToken() {
  window.sessionStorage.removeItem(unlockTokenKey());
}
