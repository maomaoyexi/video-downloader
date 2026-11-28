import assert from "node:assert/strict";
import { createHmac, webcrypto } from "node:crypto";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { setImmediate } from "node:timers/promises";
import { createContext, runInContext } from "node:vm";

test("Firefox 的发送者地址省略片段时，网页脚本仍能送达签名请求", async () => {
  const key = Buffer.alloc(32, 42);
  const nonce = Buffer.alloc(16, 17).toString("base64url");
  const expiry = Math.floor(Date.now() / 1000) + 60;
  const endpoint = "http://127.0.0.1:23841/cookie-bridge/v1/";
  const canonical = ["cookie-bridge-v1", "23841", "bilibili", nonce, expiry].join("\n");
  const mac = createHmac("sha256", key).update(canonical).digest("base64url");
  const status = {};
  const state = { pairingCode: key.toString("base64url") };
  let postCount = 0;
  let handler;
  let completed;
  const runtime = {
    id: "test-extension",
    onMessage: { addListener: listener => { handler = listener; } },
    sendMessage(message) {
      const reply = handler(message, {
        id: runtime.id,
        url: endpoint,
        frameId: 0,
        tab: { incognito: false, cookieStoreId: "firefox-default" }
      });
      completed = Promise.resolve(reply);
      return completed;
    }
  };
  const execution = createContext({
    URL, TextEncoder, Uint8Array, AbortController, setTimeout, clearTimeout, atob, btoa, crypto: webcrypto,
    location: new URL(endpoint + "#" + ["bilibili", nonce, expiry, mac].join(".")),
    document: { getElementById: () => status },
    browser: {
      runtime,
      storage: { local: {
        get: async () => state,
        set: async fields => Object.assign(state, fields)
      } },
      permissions: { contains: async () => false }
    },
    fetch: async url => {
      assert.equal(url, endpoint);
      postCount++;
      return { ok: true };
    }
  });
  runInContext("globalThis.window = globalThis; window.top = window;", execution);
  for (const name of ["protocol.js", "background.js", "bridge-page.js"]) {
    const script = readFileSync(new URL("./firefox/" + name, import.meta.url), "utf8");
    runInContext(script, execution, { filename: name });
  }
  await completed;
  await setImmediate();
  assert.equal(status.textContent, "请在扩展中授权对应平台，再回下载工具重试。");
  assert.equal(postCount, 1);
});
