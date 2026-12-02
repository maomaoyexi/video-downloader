"use strict";

const form = document.getElementById("pairing-form");
const codeInput = document.getElementById("pairing-code");
const clearPairing = document.getElementById("clear-pairing");
const pairingState = document.getElementById("pairing-state");
const feedback = document.getElementById("feedback");
const authorizationTab = document.getElementById("authorization-tab");
const inAuthorizationTab = location.search === "?view=tab";
const buttons = Array.from(document.querySelectorAll("[data-site]"));
const storage = extensionApi?.storage?.local;
const permissions = extensionApi?.permissions;

async function refreshPopup() {
  const state = await callExtensionApi(storage, "get", PAIRING_KEY);
  const paired = Boolean(readBase64Url(state[PAIRING_KEY], 32));
  pairingState.textContent = paired ? "已与下载工具配对" : "尚未配对";
  clearPairing.hidden = !paired;
  await Promise.all(buttons.map(async button => {
    const { origin, label } = COOKIE_PLATFORMS[button.dataset.site];
    const granted = await callExtensionApi(permissions, "contains", { origins: [origin] });
    button.textContent = granted ? "撤销 " + label + " 授权" : "授权 " + label;
    button.dataset.granted = String(granted);
    button.disabled = !paired;
  }));
  return state[PAIRING_KEY];
}

form.addEventListener("submit", async event => {
  event.preventDefault();
  authorizationTab.hidden = true;
  const code = codeInput.value.trim();
  if (!readBase64Url(code, 32)) {
    feedback.textContent = code ? "配对码格式有误，请重新复制。" : "请先粘贴下载工具的配对码。";
    return;
  }
  feedback.textContent = "正在保存配对…若长时间停在此处，浏览器可能未响应扩展存储请求。";
  try {
    await callExtensionApi(storage, "set", { [PAIRING_KEY]: code });
    form.reset();
  } catch {
    feedback.textContent = "无法保存配对码，请检查浏览器是否支持扩展存储。";
    return;
  }
  try {
    const savedCode = await refreshPopup();
    feedback.textContent = savedCode === code
      ? "配对码已保存，请授权需要获取 Cookie 的平台。"
      : "未能确认配对码已保存，请重新打开扩展检查。";
  } catch {
    feedback.textContent = "已写入配对码，但浏览器未能读取配对或站点授权状态。";
  }
});

clearPairing.addEventListener("click", async () => {
  authorizationTab.hidden = true;
  try {
    await callExtensionApi(storage, "remove", PAIRING_KEY);
    await callExtensionApi(permissions, "remove", { origins: Object.values(COOKIE_PLATFORMS).map(site => site.origin) });
    form.reset();
    feedback.textContent = "配对已取消。";
    await refreshPopup();
  } catch {
    feedback.textContent = "浏览器未能更新配对或授权状态，请重新打开扩展检查。";
  }
});

buttons.forEach(button => button.addEventListener("click", async () => {
  const { origin, label } = COOKIE_PLATFORMS[button.dataset.site];
  const origins = [origin];
  const revoke = button.dataset.granted === "true";
  authorizationTab.hidden = true;
  try {
    await callExtensionApi(permissions, revoke ? "remove" : "request", { origins });
    await refreshPopup();
    const granted = button.dataset.granted === "true";
    if (revoke) {
      feedback.textContent = granted ? "浏览器未能撤销 " + label + " 的权限。" : label + " 授权已撤销。";
    } else if (granted) {
      feedback.textContent = label + " 已授权，可回到下载工具获取 Cookie。";
    } else {
      feedback.textContent = "浏览器未授予访问 " + label + " 的权限。" + (inAuthorizationTab
        ? "请到浏览器的扩展管理中检查网站访问权限。"
        : "如果没有弹出确认框，可在标签页中重试。");
      authorizationTab.hidden = inAuthorizationTab;
    }
  } catch {
    feedback.textContent = "浏览器未能更新站点授权。";
    authorizationTab.hidden = revoke || inAuthorizationTab;
  }
}));

refreshPopup().catch(() => {
  if (!storage?.get || pairingState.textContent.startsWith("正在加载")) {
    pairingState.textContent = "无法读取浏览器的扩展存储。";
  } else {
    feedback.textContent = "无法读取浏览器的站点授权状态。";
  }
});
