"use strict";

if (window === window.top && location.protocol === "http:" && location.hostname === "127.0.0.1" &&
    location.port && location.pathname === BRIDGE_PATH && !location.search && location.hash) {
  const showStatus = message => {
    let status = document.getElementById("cookie-bridge-status");
    if (!status) {
      status = document.createElement("p");
      status.setAttribute("role", "status");
      document.body.append(status);
    }
    status.textContent = message;
  };
  const unavailable = "浏览器未能启动扩展后台，请确认扩展已启用并支持本机页面，再回下载工具重试。";
  const fragment = location.hash;
  callExtensionApi(extensionApi?.runtime, "sendMessage", { type: "cookie-bridge-v1", fragment }).then(async reply => {
    if (typeof reply === "string") return showStatus(reply);
    if (typeof reply?.envelope !== "string" || typeof reply.message !== "string") return showStatus(unavailable);

    const [, nonce, expiryText] = fragment.split(".");
    const expiry = Number(expiryText);
    const maxSize = MAX_COOKIE_BYTES + 28;
    const invalidEnvelope = bridgeFailure("回填页", "请求或加密数据校验失败");
    if (location.hash !== fragment || !readBase64Url(nonce, 16) || !Number.isSafeInteger(expiry) ||
        reply.envelope.length > 4 * Math.ceil(maxSize / 3)) return showStatus(invalidEnvelope);
    let envelope;
    try {
      const binary = atob(reply.envelope);
      if (binary.length <= 28 || binary.length > maxSize) return showStatus(invalidEnvelope);
      envelope = Uint8Array.from(binary, character => character.charCodeAt(0));
    } catch {
      return showStatus(invalidEnvelope);
    }
    const failure = await postBridgeEnvelope(location.origin + BRIDGE_PATH, nonce, expiry, envelope, "same-origin");
    showStatus(failure ? bridgeFailure("回填页", failure.reason) : reply.message);
  }, () => showStatus(unavailable));
}
