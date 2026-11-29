"use strict";

const workerBackground = typeof importScripts === "function";
const MAX_REQUEST_LIFETIME = 120;
const REQUEST_PATTERN = /^#(bilibili|youtube|twitter)\.([A-Za-z0-9_-]{22})\.([1-9]\d{0,11})\.([A-Za-z0-9_-]{43})$/;
const NETSCAPE_HEADER = "# Netscape HTTP Cookie File\n";
const NO_CONTROLS = /^[^\x00-\x1f\x7f-\x9f]*$/;
const VALID_NAME = /^[!#$%&'*+.^_\x60|~0-9a-zA-Z-]+$/;
const SIGNING = { name: "HMAC", hash: "SHA-256" };
const storage = extensionApi.storage.local;
const MESSAGES = Object.freeze({
  missingPermission: "请在扩展中授权对应平台，再回下载工具重试。",
  noCookies: "当前浏览器没有可用的站点 Cookie。登录后回下载工具重试。",
  noTwitterLogin: "当前浏览器没有可用的 Twitter/X 登录 Cookie。请在 x.com 登录后回下载工具重试。",
  permissionError: "浏览器无法检查站点授权。请在扩展中检查对应平台的授权状态。",
  storeError: "浏览器无法确定当前标签页的 Cookie 存储，请在普通标签页重试。",
  readError: "浏览器无法读取这个平台的 Cookie。请确认已在该浏览器登录并授权。",
  requestError: "浏览器无法处理本次配对请求，请回下载工具重试。"
});

let claimQueue = Promise.resolve();

function nowSeconds() {
  return Math.floor(Date.now() / 1000);
}

function parseRequest(source, fragment) {
  let url;
  try {
    url = new URL(source);
  } catch {
    return null;
  }
  if (url.protocol !== "http:" || url.hostname !== "127.0.0.1" || !url.port ||
      url.username || url.password || url.pathname !== BRIDGE_PATH || url.search) return null;
  if (typeof fragment !== "string" || (url.hash && url.hash !== fragment)) return null;
  const match = REQUEST_PATTERN.exec(fragment);
  if (!match) return null;
  const [, platform, nonce, expiryText, mac] = match;
  const expiry = Number(expiryText);
  const now = nowSeconds();
  const signature = readBase64Url(mac, 32);
  if (expiry <= now || expiry > now + MAX_REQUEST_LIFETIME || !readBase64Url(nonce, 16) || !signature) return null;
  return {
    endpoint: url.origin + BRIDGE_PATH,
    platform,
    nonce,
    expiry,
    signature,
    canonical: utf8.encode(["cookie-bridge-v1", url.port, platform, nonce, expiryText].join("\n"))
  };
}

function claimRequest(request, pairingCode) {
  // Serialize claims so navigation or a duplicate message cannot consume the same request twice.
  const claim = claimQueue.then(async () => {
    const state = await callExtensionApi(storage, "get", [PAIRING_KEY, "recentRequests"]);
    const now = nowSeconds();
    if (state[PAIRING_KEY] !== pairingCode || request.expiry <= now) return false;
    const recent = Object.entries(state.recentRequests ?? {}).filter(([, expiry]) => expiry > now);
    if (recent.some(([nonce]) => nonce === request.nonce)) return false;
    recent.push([request.nonce, request.expiry]);
    await callExtensionApi(storage, "set", { recentRequests: Object.fromEntries(recent) });
    return true;
  });
  claimQueue = claim.catch(() => {});
  return claim;
}

function cookieRow(cookie, { domain, includeSubdomains }) {
  const host = cookie.domain.toLowerCase().replace(/^\./, "");
  if ((host !== domain && !(includeSubdomains && host.endsWith("." + domain))) ||
      !host.split(".").every(label => /^[a-z0-9-]+$/.test(label)) ||
      cookie.partitionKey || cookie.firstPartyDomain) return null;
  const cookieDomain = (cookie.hostOnly ? "" : ".") + host;
  const expires = cookie.session ? "" : String(Math.floor(cookie.expirationDate));
  if (cookieDomain.length > 253 || !cookie.path.startsWith("/") ||
      !NO_CONTROLS.test(cookie.path) || !NO_CONTROLS.test(cookie.value) ||
      !VALID_NAME.test(cookie.name) || !/^(?:[1-9]\d*)?$/.test(expires)) return null;
  return [
    (cookie.httpOnly ? "#HttpOnly_" : "") + cookieDomain,
    cookie.hostOnly ? "FALSE" : "TRUE",
    cookie.path,
    cookie.secure ? "TRUE" : "FALSE",
    expires,
    cookie.name,
    cookie.value
  ].join("\t") + "\n";
}

async function chromiumCookieStore(tab) {
  let stores;
  try {
    stores = await callExtensionApi(extensionApi.cookies, "getAllCookieStores");
  } catch {
    // Some Android browsers support getAll but do not expose cookie-store enumeration.
  }
  const mappedStores = Array.isArray(stores)
    ? stores.filter(store => Array.isArray(store?.tabIds) && store.tabIds.length > 0)
    : [];
  if (mappedStores.length > 0) {
    const storeId = mappedStores.find(store => store.tabIds.includes(tab.id))?.id;
    if (typeof storeId === "string" && storeId) return storeId;
    throw new Error("Current tab not found in cookie stores");
  }

  // Chromium defaults to this worker's browser context. Never pick another enumerated store.
  if (tab.incognito !== false || extensionApi.extension?.inIncognitoContext === true) {
    throw new Error("Default cookie store requires a normal browsing context");
  }
  return undefined;
}

async function readSiteCookies(filters, site) {
  const cookies = await callExtensionApi(extensionApi.cookies, "getAll", filters);
  const records = [NETSCAPE_HEADER];
  let byteLength = utf8.encode(NETSCAPE_HEADER).length;
  let hasLoginCookie = !site.loginCookie;
  const now = nowSeconds();
  for (const cookie of cookies) {
    const row = cookieRow(cookie, site);
    if (!row) continue;
    // Twitter/X login must be available to both x.com and api.x.com at their API paths.
    if (cookie.name === site.loginCookie && !cookie.hostOnly && cookie.path === "/" &&
        cookie.value.trim() && (cookie.session || cookie.expirationDate > now)) {
      hasLoginCookie = true;
    }
    byteLength += utf8.encode(row).length;
    if (byteLength > MAX_COOKIE_BYTES) throw new Error("Cookie file too large");
    records.push(row);
  }
  if (!hasLoginCookie) return { body: "# prototype-error: no-cookies", message: MESSAGES.noTwitterLogin };
  return records.length === 1
    ? { body: "# prototype-error: no-cookies", message: MESSAGES.noCookies }
    : { body: records.join(""), message: "已传回下载工具，按返回键查看导入结果。" };
}

async function exportSiteCookies(platform, tab) {
  const site = COOKIE_PLATFORMS[platform];
  const { origin, domain } = site;
  const browserError = "# prototype-error: browser-error";
  try {
    if (!await callExtensionApi(extensionApi.permissions, "contains", { origins: [origin] })) {
      return { body: "# prototype-error: missing-permission", message: MESSAGES.missingPermission };
    }
  } catch {
    return { body: browserError, message: MESSAGES.permissionError };
  }

  const filters = { domain };
  try {
    if (workerBackground) {
      const storeId = await chromiumCookieStore(tab);
      if (storeId !== undefined) filters.storeId = storeId;
    } else {
      if (!tab.cookieStoreId) throw new Error("Current cookie store unavailable");
      filters.storeId = tab.cookieStoreId;
      filters.firstPartyDomain = "";
    }
  } catch {
    return { body: browserError, message: MESSAGES.storeError };
  }
  try {
    return await readSiteCookies(filters, site);
  } catch {
    return { body: browserError, message: MESSAGES.readError };
  }
}

async function encryptResult(request, hmacKey, body) {
  const aesBytes = await crypto.subtle.sign("HMAC", hmacKey, utf8.encode("cookie-bridge-v1 encryption"));
  const aesKey = await crypto.subtle.importKey("raw", aesBytes, "AES-GCM", false, ["encrypt"]);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ciphertext = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv, additionalData: request.canonical },
    aesKey,
    utf8.encode(body)
  );
  const envelope = new Uint8Array(iv.length + ciphertext.byteLength);
  envelope.set(iv);
  envelope.set(new Uint8Array(ciphertext), iv.length);
  return envelope;
}

function encodeEnvelope(envelope) {
  // Chromium runtime messages serialize to JSON, so send the ciphertext as a string.
  let binary = "";
  for (let offset = 0; offset < envelope.length; offset += 8192) {
    binary += String.fromCharCode(...envelope.subarray(offset, offset + 8192));
  }
  return btoa(binary);
}

async function processRequest(message, sender) {
  const request = parseRequest(sender.url, message.fragment);
  if (!request) return "这次获取请求已失效，请回下载工具重试。";
  if (!sender.tab || sender.tab.incognito) return "请用普通浏览标签页获取 Cookie。";
  const { [PAIRING_KEY]: pairingCode } = await callExtensionApi(storage, "get", PAIRING_KEY);
  const keyBytes = readBase64Url(pairingCode, 32);
  if (!keyBytes) return "请先打开扩展的配对页面并完成配对。";
  const hmacKey = await crypto.subtle.importKey("raw", keyBytes, SIGNING, false, ["verify", "sign"]);
  if (!await crypto.subtle.verify("HMAC", hmacKey, request.signature, request.canonical)) {
    return "下载工具配对已失效，请使用当前配对码重新配对。";
  }
  if (!await claimRequest(request, pairingCode)) return "这次获取请求已处理或失效，请回下载工具查看。";
  const result = await exportSiteCookies(request.platform, sender.tab);
  const activePairing = await callExtensionApi(storage, "get", PAIRING_KEY);
  if (activePairing[PAIRING_KEY] !== pairingCode) return "配对已取消，请回下载工具重试。";
  let envelope;
  try {
    envelope = await encryptResult(request, hmacKey, result.body);
  } catch {
    return bridgeFailure("扩展后台", "加密失败");
  }
  const failure = await postBridgeEnvelope(request.endpoint, request.nonce, request.expiry, envelope, "cors");
  if (!failure) return result.message;
  if (!failure.retryable || !workerBackground || extensionApi.extension?.inIncognitoContext === true ||
      sender.tab.incognito !== false || request.expiry <= nowSeconds()) {
    return bridgeFailure("扩展后台", failure.reason);
  }
  // The requesting isolated content script can POST to its own loopback origin.
  return { envelope: encodeEnvelope(envelope), message: result.message };
}

extensionApi.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message?.type !== "cookie-bridge-v1" || sender.id !== extensionApi.runtime.id || sender.frameId !== 0) {
    return false;
  }
  const reply = processRequest(message, sender).catch(() => MESSAGES.requestError);
  if (!workerBackground) return reply;
  // Chromium keeps the response channel open when the listener returns true.
  void reply.then(sendResponse);
  return true;
});
