import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { setImmediate } from "node:timers/promises";
import { test } from "node:test";
import { createContext, runInContext } from "node:vm";
import { Window } from "../../tests/node_modules/happy-dom/lib/index.js";

const popupSource = new URL("./firefox/", import.meta.url);
const popupHtml = readFileSync(new URL("popup.html", popupSource), "utf8");
const scripts = ["protocol.js", "popup.js"].map(name => [
  name, readFileSync(new URL(name, popupSource), "utf8")
]);
const syntheticCode = Buffer.alloc(32, 7).toString("base64url");

function mockExtension(asyncCall) {
  const storage = {};
  const allowedOrigins = new Set();
  return {
    storage,
    allowedOrigins,
    api: {
      runtime: {},
      storage: { local: {
        get: asyncCall(key => ({ [key]: storage[key] })),
        set: asyncCall(values => { Object.assign(storage, values); }),
        remove: asyncCall(key => { delete storage[key]; })
      } },
      permissions: {
        contains: asyncCall(({ origins }) => origins.every(origin => allowedOrigins.has(origin))),
        request: asyncCall(({ origins }) => {
          origins.forEach(origin => allowedOrigins.add(origin));
          return true;
        }),
        remove: asyncCall(({ origins }) => {
          origins.forEach(origin => allowedOrigins.delete(origin));
          return true;
        })
      }
    }
  };
}

function callbackCall(method) {
  return (details, callback) => {
    if (typeof callback !== "function") throw new TypeError("Expected a browser API callback");
    queueMicrotask(() => callback(method(details)));
  };
}

async function openPopup(context, extensionApis, url = "https://extension.test/popup.html") {
  const window = new Window({
    url,
    settings: { disableJavaScriptFileLoading: true, disableCSSFileLoading: true }
  });
  context.after(() => window.close());
  const { document } = window;
  document.write(popupHtml);
  document.close();
  const execution = createContext({ document, location: window.location, TextEncoder, Uint8Array, atob, btoa, ...extensionApis });
  for (const [name, source] of scripts) {
    runInContext(source, execution, { filename: name });
  }
  await setImmediate();
  const element = id => document.getElementById(id);
  return {
    element,
    async save(code) {
      element("pairing-code").value = code;
      element("pairing-form").querySelector('button[type="submit"]').click();
      await setImmediate();
    },
    authorizationButton: document.querySelector('[data-site="bilibili"]'),
    siteButton: site => document.querySelector(`[data-site="${site}"]`)
  };
}

test("配对码为空时点击保存会在弹窗显示提示", async context => {
  const { api, storage } = mockExtension(method => async details => method(details));
  const popup = await openPopup(context, { browser: api });
  await popup.save("");
  const feedback = popup.element("feedback");
  assert.match(feedback.textContent, /配对码/);
  assert.equal(feedback.closest("[hidden]"), null);
  assert.equal(storage.pairingCode, undefined);
});

test("Firefox Promise API 可以保存配对并显示成功", async context => {
  const { api, storage } = mockExtension(method => async details => method(details));
  const popup = await openPopup(context, { browser: api });
  await popup.save(syntheticCode);
  assert.equal(storage.pairingCode, syntheticCode);
  assert.match(popup.element("pairing-state").textContent, /已.*配对/);
  assert.equal(popup.authorizationButton.disabled, false);
});

test("仅支持回调的 Chromium API 可以保存配对并授权站点", async context => {
  const { api, storage, allowedOrigins } = mockExtension(callbackCall);
  const popup = await openPopup(context, { chrome: api });
  await popup.save(syntheticCode);
  assert.equal(storage.pairingCode, syntheticCode);
  assert.match(popup.element("pairing-state").textContent, /已.*配对/);
  assert.equal(popup.authorizationButton.disabled, false);

  popup.authorizationButton.click();
  await setImmediate();
  assert.deepEqual([...allowedOrigins], ["https://*.bilibili.com/*"]);
  assert.match(popup.authorizationButton.textContent, /撤销/);
});

test("Firefox 和 Chromium 配对后可单独授权及撤销 x.com", async context => {
  for (const [apiName, directory, asyncCall, optionalPermissions] of [
    ["browser", "firefox", method => async details => method(details), "optional_permissions"],
    ["chrome", "edge", callbackCall, "optional_host_permissions"]
  ]) {
    const manifest = JSON.parse(readFileSync(new URL(`./${directory}/manifest.json`, import.meta.url), "utf8"));
    assert.ok(manifest[optionalPermissions].includes("https://x.com/*"));
    const { api, allowedOrigins } = mockExtension(asyncCall);
    const popup = await openPopup(context, { [apiName]: api });
    const twitter = popup.siteButton("twitter");
    assert.equal(twitter.disabled, true);
    await popup.save(syntheticCode);
    popup.authorizationButton.click();
    await setImmediate();
    assert.match(twitter.textContent, /^授权 Twitter\/X$/);
    twitter.click();
    await setImmediate();
    assert.deepEqual([...allowedOrigins], ["https://*.bilibili.com/*", "https://x.com/*"]);
    assert.match(twitter.textContent, /^撤销 Twitter\/X 授权$/);
    twitter.click();
    await setImmediate();
    assert.deepEqual([...allowedOrigins], ["https://*.bilibili.com/*"]);
  }
});

test("配对弹窗无法访问扩展存储时会提示浏览器限制", async context => {
  const popup = await openPopup(context, { chrome: { runtime: {} } });
  const status = [popup.element("pairing-state"), popup.element("feedback")]
    .filter(element => !element.closest("[hidden]"))
    .map(element => element.textContent).join(" ");
  assert.match(status, /浏览器|扩展|无法/);
  assert.equal(popup.authorizationButton.disabled, true);
});

test("Chromium 拒绝授予权限时提示结果并提供在完整标签页重试的入口", async context => {
  const { api, storage } = mockExtension(callbackCall);
  storage.pairingCode = syntheticCode;
  // Mirrors a browser that returns false without showing a permission prompt.
  api.permissions.request = callbackCall(() => false);
  const popup = await openPopup(context, { chrome: api });
  popup.authorizationButton.click();
  await setImmediate();
  assert.match(popup.element("feedback").textContent, /浏览器未授予.*权限/);
  assert.doesNotMatch(popup.authorizationButton.textContent, /撤销/);
  const retry = popup.element("authorization-tab");
  assert.equal(retry.hidden, false);
  assert.equal(retry.target, "_blank");
  assert.equal(retry.href, "https://extension.test/popup.html?view=tab");
});

test("Chromium 已在完整标签页时提示权限仍未授予，无需再次打开标签页", async context => {
  const { api, storage } = mockExtension(callbackCall);
  storage.pairingCode = syntheticCode;
  api.permissions.request = callbackCall(() => false);
  const popup = await openPopup(context, { chrome: api }, "https://extension.test/popup.html?view=tab");
  popup.authorizationButton.click();
  await setImmediate();
  assert.match(popup.element("feedback").textContent, /浏览器未授予.*权限/);
  assert.equal(popup.element("authorization-tab").hidden, true);
});
