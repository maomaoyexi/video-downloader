import assert from "node:assert/strict";
import { createDecipheriv, createHmac, webcrypto } from "node:crypto";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";

function runScript(directory, name, context) {
  const script = readFileSync(new URL("./" + directory + "/" + name, import.meta.url), "utf8");
  runInContext(script, context, { filename: name });
}

function createEdgeSession({
  granted = true, tabId = 42, incognito = false, workerIncognito = false, callbackOnly = false,
  stores = [{ id: "other", tabIds: [72] }, { id: "regular", tabIds: [42] }],
  cookieApi = true, permissionApi = true, workerResponse = "ok", pageResponse = "ok", signalTimeout = true,
  platform = "bilibili", domain = "bilibili.com", origin = "https://*.bilibili.com/*",
  cookieFields = [{}, { domain: ".youtube.com" }]
} = {}) {
  const key = Buffer.alloc(32, 23);
  const state = { pairingCode: key.toString("base64url") };
  const endpoint = "http://127.0.0.1:23841/cookie-bridge/v1/";
  const nonce = Buffer.alloc(16, 17).toString("base64url");
  const expiry = Math.floor(Date.now() / 1000) + 60;
  const canonical = ["cookie-bridge-v1", "23841", platform, nonce, expiry].join("\n");
  const mac = createHmac("sha256", key).update(canonical).digest("base64url");
  const fragment = "#" + [platform, nonce, expiry, mac].join(".");
  const cookie = {
    domain: `.${domain}`, hostOnly: false, path: "/", secure: true, httpOnly: true,
    session: true, name: "SYNTHETIC_COOKIE", value: "sample"
  };
  const cookieQueries = [];
  const payloads = [];
  const posts = [];
  const runtimeReplies = [];
  const runtimeId = "test-edge-extension";
  const sender = { id: runtimeId, url: endpoint, frameId: 0, tab: { id: tabId, incognito } };
  let handler;
  let completion;
  let storeQueries = 0;
  const runtime = {
    id: runtimeId,
    onMessage: { addListener: listener => { handler = listener; } },
    sendMessage(message, callback) {
      completion = new Promise(resolve => {
        assert.equal(handler(message, sender, result => {
          const serialized = JSON.stringify(result);
          const parsed = JSON.parse(serialized);
          runtimeReplies.push(serialized);
          if (callbackOnly) callback(parsed);
          resolve(parsed);
        }), true);
      });
      if (!callbackOnly) return completion;
    }
  };
  const asyncMethod = operation => callbackOnly ? (...args) => {
    const callback = args.pop();
    assert.equal(typeof callback, "function");
    queueMicrotask(() => callback(operation(...args)));
  } : async (...args) => operation(...args);
  const chrome = {
    runtime,
    extension: { inIncognitoContext: workerIncognito },
    storage: { local: {
      get: asyncMethod(() => state),
      set: asyncMethod(fields => { Object.assign(state, fields); })
    } },
    permissions: permissionApi ? { contains: asyncMethod(({ origins }) => {
      assert.deepEqual(Array.from(origins), [origin]);
      return granted;
    }) } : undefined,
    cookies: {
      getAllCookieStores: stores === null ? undefined : asyncMethod(() => {
        storeQueries++;
        return stores;
      }),
      getAll: cookieApi ? asyncMethod(filters => {
        cookieQueries.push({ ...filters });
        return [
          ...cookieFields.map(fields => ({ ...cookie, ...fields })),
          { ...cookie, partitionKey: { topLevelSite: `https://${domain}` } }
        ];
      }) : undefined
    }
  };
  function postFrom(source, outcome) {
    return async (url, options) => {
      posts.push(source);
      assert.equal(new URL(url, endpoint).href, endpoint);
      assert.equal(options.method, "POST");
      const headers = new Headers(options.headers);
      assert.equal(headers.get("authorization"), "Bearer " + nonce);
      assert.equal(headers.get("content-type"), "application/octet-stream");
      assert.equal(options.credentials, "omit");
      assert.equal(options.redirect, "error");
      if (source === "page") assert.equal(options.mode, "same-origin");
      assert(options.signal instanceof AbortSignal);
      const aesKey = createHmac("sha256", key).update("cookie-bridge-v1 encryption").digest();
      const envelope = Buffer.from(await new Response(options.body).arrayBuffer());
      const decipher = createDecipheriv("aes-256-gcm", aesKey, envelope.subarray(0, 12));
      decipher.setAAD(Buffer.from(canonical));
      decipher.setAuthTag(envelope.subarray(-16));
      const plaintext = Buffer.concat([decipher.update(envelope.subarray(12, -16)), decipher.final()]).toString();
      if (outcome === "network-error") throw new TypeError("Failed to fetch");
      if (outcome === "timeout") {
        return new Promise((_, reject) => {
          options.signal.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")), { once: true });
        });
      }
      if (outcome === "http-error") return { ok: false, status: 403 };
      payloads.push(plaintext);
      return { ok: true, status: 200 };
    };
  }
  const webGlobals = {
    URL, TextEncoder, Uint8Array, AbortController, setTimeout: callback => setTimeout(callback, 5), clearTimeout, atob, btoa,
    AbortSignal: signalTimeout ? AbortSignal : class {}
  };
  const worker = createContext({
    ...webGlobals, crypto: webcrypto, chrome,
    importScripts: (...names) => names.forEach(name => runScript("firefox", name, worker)),
    fetch: postFrom("worker", workerResponse)
  });
  const manifest = JSON.parse(readFileSync(new URL("./edge/manifest.json", import.meta.url), "utf8"));
  runScript("edge", manifest.background.service_worker, worker);
  return {
    cookieQueries, payloads, posts, runtimeReplies,
    get storeQueries() { return storeQueries; },
    async openPage() {
      const { promise: statusText, resolve } = Promise.withResolvers();
      const status = { set textContent(value) { resolve(value); } };
      const window = {};
      window.top = window;
      const page = createContext({
        ...webGlobals, chrome: { runtime },
        fetch: postFrom("page", pageResponse),
        location: new URL(endpoint + fragment),
        document: { getElementById: () => status },
        window
      });
      for (const name of manifest.content_scripts[0].js) runScript("firefox", name, page);
      return statusText;
    }
  };
}

test("Edge 按请求标签页选择 Cookie 存储并将指定平台 Cookie 加密传回", async () => {
  const edge = createEdgeSession();
  assert.equal(await edge.openPage(), "已传回下载工具，按返回键查看导入结果。");
  assert.deepEqual(edge.cookieQueries, [{ domain: "bilibili.com", storeId: "regular" }]);
  assert.deepEqual(edge.payloads, [
    "# Netscape HTTP Cookie File\n#HttpOnly_.bilibili.com\tTRUE\t/\tTRUE\t\tSYNTHETIC_COOKIE\tsample\n"
  ]);
  assert.equal(await edge.openPage(), "这次获取请求已处理或失效，请回下载工具查看。");
  assert.equal(edge.storeQueries, 1);
  assert.equal(edge.payloads.length, 1);
});

const twitterSite = { platform: "twitter", domain: "x.com", origin: "https://x.com/*" };
const twitterLogin = { name: "auth_token", value: "synthetic-login" };

test("Chromium 收到已配对的 X 请求时只加密回传 x.com 的 Cookie", async () => {
  const edge = createEdgeSession({ ...twitterSite, cookieFields: [
    twitterLogin, { name: "ct0", value: "synthetic-csrf" },
    { ...twitterLogin, domain: ".twitter.com" }, { ...twitterLogin, domain: ".api.x.com" },
    { domain: ".bilibili.com" }
  ] });
  assert.match(await edge.openPage(), /已传回下载工具/);
  assert.deepEqual(edge.cookieQueries, [{ domain: "x.com", storeId: "regular" }]);
  assert.deepEqual(edge.payloads, [
    "# Netscape HTTP Cookie File\n" +
    "#HttpOnly_.x.com\tTRUE\t/\tTRUE\t\tauth_token\tsynthetic-login\n" +
    "#HttpOnly_.x.com\tTRUE\t/\tTRUE\t\tct0\tsynthetic-csrf\n"
  ]);
});

test("X 未登录时提示登录且不会回填匿名 Cookie", async () => {
  for (const invalidLogin of [
    { domain: ".twitter.com" }, { domain: ".api.x.com" }, { domain: "x.com", hostOnly: true },
    { value: "" }, { session: false, expirationDate: 1 }, { path: "/account" },
    { partitionKey: { topLevelSite: "https://x.com" } }
  ]) {
    const edge = createEdgeSession({ ...twitterSite, cookieFields: [{}, { ...twitterLogin, ...invalidLogin }] });
    assert.match(await edge.openPage(), /请在 x\.com 登录/);
    assert.deepEqual(edge.payloads, ["# prototype-error: no-cookies"]);
  }
});

test("仅提供回调接口的 Chromium 可以将加密结果回传到本机", async () => {
  const edge = createEdgeSession({ callbackOnly: true });
  assert.equal(await edge.openPage(), "已传回下载工具，按返回键查看导入结果。");
  assert.deepEqual(edge.cookieQueries, [{ domain: "bilibili.com", storeId: "regular" }]);
  assert.equal(edge.payloads.length, 1);
});

test("Edge 未授权时显示提示，无需读取浏览器 Cookie 存储", async () => {
  for (const site of [{}, twitterSite]) {
    const edge = createEdgeSession({ ...site, granted: false });
    assert.equal(await edge.openPage(), "请在扩展中授权对应平台，再回下载工具重试。");
    assert.equal(edge.storeQueries, 0);
    assert.deepEqual(edge.payloads, ["# prototype-error: missing-permission"]);
  }
});

test("Edge 从 InPrivate 标签页发起时拒绝读取和传输", async () => {
  const edge = createEdgeSession({ incognito: true, workerResponse: "network-error" });
  assert.equal(await edge.openPage(), "请用普通浏览标签页获取 Cookie。");
  assert.equal(edge.storeQueries, 0);
  assert.deepEqual(edge.payloads, []);
  assert.deepEqual(edge.posts, []);
});

test("Edge 无法匹配标签页时不会改用其他 Cookie 存储", async () => {
  const edge = createEdgeSession({ tabId: 99 });
  assert.match(await edge.openPage(), /标签页.*Cookie 存储/);
  assert.equal(edge.storeQueries, 1);
  assert.deepEqual(edge.cookieQueries, []);
  assert.deepEqual(edge.payloads, ["# prototype-error: browser-error"]);
});

test("Chromium 未提供可用的标签页存储列表时使用普通浏览上下文", async () => {
  for (const stores of [null, [], [{ id: "regular", tabIds: [] }]]) {
    const edge = createEdgeSession({ stores, callbackOnly: true });
    assert.match(await edge.openPage(), /已传回下载工具/);
    assert.deepEqual(edge.cookieQueries, [{ domain: "bilibili.com" }]);
    assert.equal(edge.payloads.length, 1);
  }
});

test("Chromium 私密上下文不会使用默认 Cookie 存储", async () => {
  for (const settings of [{ incognito: true }, { workerIncognito: true }]) {
    const edge = createEdgeSession({ ...settings, stores: [] });
    assert.match(await edge.openPage(), /普通.*标签页/);
    assert.deepEqual(edge.cookieQueries, []);
  }
});

test("Chromium 会分别提示站点授权接口和 Cookie 读取接口失败", async () => {
  assert.match(await createEdgeSession({ permissionApi: false }).openPage(), /无法检查.*站点授权/);
  assert.match(await createEdgeSession({ cookieApi: false }).openPage(), /无法读取.*Cookie/);
});

test("Chromium 后台请求遇到网络错误时，由内容脚本同源回传加密数据", async () => {
  const edge = createEdgeSession({ callbackOnly: true, workerResponse: "network-error" });
  assert.match(await edge.openPage(), /已传回下载工具/);
  assert.deepEqual(edge.posts, ["worker", "page"]);
  assert.equal(edge.cookieQueries.length, 1);
  assert.equal(edge.payloads.length, 1);
  assert.match(edge.payloads[0], /\tSYNTHETIC_COOKIE\tsample\n$/);
  assert.equal(typeof JSON.parse(edge.runtimeReplies[0]), "object");
  assert.doesNotMatch(edge.runtimeReplies[0], /SYNTHETIC_COOKIE|Netscape HTTP Cookie File|pairingCode/);
  assert.match(await edge.openPage(), /已处理或失效/);
  assert.deepEqual(edge.posts, ["worker", "page"]);
});

test("Chromium 后台和同源回传都失败时显示本机回传失败", async () => {
  const edge = createEdgeSession({ workerResponse: "network-error", pageResponse: "network-error" });
  assert.match(await edge.openPage(), /本机回传失败.*回填页.*网络/);
  assert.deepEqual(edge.posts, ["worker", "page"]);
  assert.deepEqual(edge.payloads, []);
});

test("Chromium 收到接收端 HTTP 拒绝时不发起同源重试", async () => {
  const edge = createEdgeSession({ workerResponse: "http-error" });
  assert.match(await edge.openPage(), /本机回传失败.*扩展后台.*HTTP 403/);
  assert.deepEqual(edge.posts, ["worker"]);
  assert.deepEqual(edge.payloads, []);
});

test("Chromium 回填页补发超时和 HTTP 拒绝时显示对应状态", async () => {
  const timedOut = createEdgeSession({ workerResponse: "network-error", pageResponse: "timeout" });
  assert.match(await timedOut.openPage(), /回填页.*超时/);
  const rejected = createEdgeSession({ workerResponse: "network-error", pageResponse: "http-error" });
  assert.match(await rejected.openPage(), /回填页.*HTTP 403/);
});

test("Chromium 缺少 AbortSignal.timeout 时后台和内容脚本仍可回传", async () => {
  const background = createEdgeSession({ signalTimeout: false });
  assert.match(await background.openPage(), /已传回下载工具/);
  assert.deepEqual(background.posts, ["worker"]);

  const page = createEdgeSession({ signalTimeout: false, workerResponse: "network-error" });
  assert.match(await page.openPage(), /已传回下载工具/);
  assert.deepEqual(page.posts, ["worker", "page"]);
});
