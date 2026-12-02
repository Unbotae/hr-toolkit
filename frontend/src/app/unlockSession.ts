import {browserScope} from "../features/center/scope";
const WINDOW_ID_KEY = "hr-browser-window-id";
function tokenKey(){const id=browserScope().nodeId;return id?"hr-unlock-token:"+id:"hr-unlock-token";}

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

export function storedUnlockToken() {
  return window.sessionStorage.getItem(tokenKey());
}

export function storeUnlockToken(token: string) {
  window.sessionStorage.setItem(tokenKey(), token);
}

export function clearUnlockToken() {
  window.sessionStorage.removeItem(tokenKey());
}
