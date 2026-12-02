"use strict";

const extensionApi = globalThis.browser ?? globalThis.chrome;
const BRIDGE_PATH = "/cookie-bridge/v1/";
const PAIRING_KEY = "pairingCode";
const MAX_COOKIE_BYTES = 2 * 1024 * 1024;
const SEND_ERROR = "本机回传失败";
const COOKIE_PLATFORMS = Object.freeze({
  bilibili: { domain: "bilibili.com", origin: "https://*.bilibili.com/*", label: "B 站", includeSubdomains: true },
  youtube: { domain: "youtube.com", origin: "https://*.youtube.com/*", label: "YouTube", includeSubdomains: true },
  twitter: {
    domain: "x.com", origin: "https://x.com/*", label: "Twitter/X", includeSubdomains: false, loginCookie: "auth_token"
  }
});

const utf8 = new TextEncoder();

async function postBridgeEnvelope(endpoint, nonce, expiry, envelope, mode) {
  const remaining = expiry * 1000 - Date.now();
  if (remaining <= 0) return { reason: "请求已过期" };
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.min(remaining, 8000));
  try {
    const response = await fetch(endpoint, {
      method: "POST",
      headers: { Authorization: "Bearer " + nonce, "Content-Type": "application/octet-stream" },
      body: envelope,
      mode,
      credentials: "omit",
      cache: "no-store",
      redirect: "error",
      referrerPolicy: "no-referrer",
      signal: controller.signal
    });
    if (response.ok) return null;
    const status = response.status;
    return { reason: status >= 100 && status <= 599 ? `接收端返回 HTTP ${status}` : "接收端未确认回传" };
  } catch {
    return { reason: controller.signal.aborted ? "连接超时" : "网络请求失败", retryable: true };
  } finally {
    clearTimeout(timer);
  }
}

function bridgeFailure(stage, reason) {
  return `${SEND_ERROR}（${stage}：${reason}）。请回下载工具重新点「获取 Cookie」。`;
}

async function callExtensionApi(namespace, method, ...args) {
  if (typeof namespace?.[method] !== "function") {
    throw new Error("Extension API unavailable: " + method);
  }
  if (globalThis.browser) return namespace[method](...args);

  // Chromium and Chromium-based browsers can expose callback-only methods.
  return new Promise((resolve, reject) => {
    const result = namespace[method](...args, value => {
      const error = extensionApi.runtime?.lastError;
      if (error) reject(new Error(error.message));
      else resolve(value);
    });
    if (typeof result?.then === "function") result.then(resolve, reject);
  });
}

function readBase64Url(text, size) {
  if (typeof text !== "string" || text.length !== Math.ceil(size * 4 / 3) || !/^[A-Za-z0-9_-]+$/.test(text)) return null;
  try {
    const encoded = text.replace(/-/g, "+").replace(/_/g, "/");
    const binary = atob(encoded);
    if (binary.length !== size || btoa(binary).replace(/=+$/, "") !== encoded) return null;
    return Uint8Array.from(binary, character => character.charCodeAt(0));
  } catch {
    return null;
  }
}
