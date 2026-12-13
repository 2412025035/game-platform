/**
 * GM 后端的 HTTP 客户端。
 *
 * <p>前端（gm-web）与后端（gm）是**两个部署件**：页面由静态托管 / nginx 提供，接口在另一个来源。
 * 所以这里不再依赖「浏览器在同源请求里自动带 Basic 凭据」—— 凭据由登录表单收集，
 * 按 Authorization 头逐请求发送（跨域时会触发预检，后端 CORS 必须显式允许这个头）。
 *
 * <p>凭据存 sessionStorage 而不是 localStorage：Basic 头只是 base64，等价于明文口令。
 * 关掉标签页就失效，比「下次开机自动登录」更接近管理端的默认姿态。
 * 失效条件：要「记住我」或换成服务端会话 / 令牌时，这一段与 App.vue 的登录态要一起改。
 */

import { t } from "./i18n.js";

const STORAGE_KEY = "gm.basic";

/** 后端基地址：优先读部署目录里的 config.js（改配置不用重新构建），其次构建期变量，最后同源。 */
export function apiBase() {
  const runtime = typeof window !== "undefined" ? window.__GM_API_BASE__ : "";
  const buildTime = import.meta.env.VITE_GM_API_BASE || "";
  return String(runtime || buildTime || "").replace(/\/+$/, "");
}

function url(path) {
  return apiBase() + path;
}

function readStored() {
  try {
    return sessionStorage.getItem(STORAGE_KEY) || "";
  } catch (e) {
    // 隐私模式 / 禁用存储：退化成仅内存，刷新后要重新登录。
    return "";
  }
}

let authorization = readStored();

function encodeBasic(username, password) {
  // 先按 UTF-8 取字节再 base64：btoa 直接吃字符串会在非 ASCII 口令上抛 InvalidCharacterError。
  const bytes = new TextEncoder().encode(username + ":" + password);
  let binary = "";
  for (const byte of bytes) {
    binary += String.fromCharCode(byte);
  }
  return "Basic " + btoa(binary);
}

export function hasCredentials() {
  return authorization !== "";
}

export function setCredentials(username, password) {
  authorization = encodeBasic(username, password);
  try {
    sessionStorage.setItem(STORAGE_KEY, authorization);
  } catch (e) {
    // 存不进去也不影响本次会话：authorization 已在内存里。
  }
}

export function clearCredentials() {
  authorization = "";
  try {
    sessionStorage.removeItem(STORAGE_KEY);
  } catch (e) {
    // 同上，忽略。
  }
}

function notifyUnauthorized() {
  if (typeof window !== "undefined") {
    window.dispatchEvent(new CustomEvent("gm:unauthorized"));
  }
}

/** 一次接口失败：带上 HTTP 状态与机器可读原因码，界面按它们决定提示什么。 */
export class ApiError extends Error {
  constructor(status, reason, message) {
    super(message || reason || "HTTP " + status);
    this.status = status;
    this.reason = reason;
  }
}

function safeJson(text) {
  try {
    return JSON.parse(text);
  } catch (e) {
    return null;
  }
}

async function request(path, options = {}) {
  const headers = { ...(options.headers || {}) };
  if (authorization) {
    headers.Authorization = authorization;
  }
  let response;
  try {
    // credentials: include —— 后端允许跨域凭据；Basic 头仍然要手动带（浏览器不会替跨域请求加）。
    response = await fetch(url(path), { ...options, headers, credentials: "include" });
  } catch (e) {
    throw new ApiError(0, "NETWORK", t("error.network", { msg: e.message }));
  }
  if (response.status === 401) {
    clearCredentials();
    notifyUnauthorized();
    throw new ApiError(401, "UNAUTHENTICATED", t("error.unauthorized"));
  }
  if (response.status === 403) {
    // 跨域被拒时后端也回 403（Invalid CORS request），提示里要同时覆盖「角色不足」与「来源没配」。
    throw new ApiError(403, "FORBIDDEN", t("error.forbidden"));
  }
  const text = await response.text();
  const data = text ? safeJson(text) : null;
  if (!response.ok) {
    throw new ApiError(response.status, data && (data.reason || data.error),
      (data && data.message) || text.slice(0, 200) || "HTTP " + response.status);
  }
  return data;
}

function query(params) {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== "") {
      search.set(key, value);
    }
  }
  return search.toString();
}

/**
 * multipart 上传：**不能**手动设 Content-Type —— 浏览器要自己写 boundary。
 *
 * <p>为什么单独一个函数而不是给 {@link request} 加分支：一旦有人图省事在 request 里
 * 统一设 application/json，multipart 的 boundary 就会被顶掉，后端收到一个解析不了的表单，
 * 报错却是「缺少 file 参数」—— 排查方向会被带偏到权限/路径上。
 */
async function upload(path, formData) {
  const headers = {};
  if (authorization) {
    headers.Authorization = authorization;
  }
  let response;
  try {
    response = await fetch(url(path), {
      method: "POST",
      headers,
      body: formData,
      credentials: "include",
    });
  } catch (e) {
    throw new ApiError(0, "NETWORK", t("error.network", { msg: e.message }));
  }
  if (response.status === 401) {
    clearCredentials();
    notifyUnauthorized();
    throw new ApiError(401, "UNAUTHENTICATED", t("error.unauthorized"));
  }
  if (response.status === 403) {
    throw new ApiError(403, "FORBIDDEN", t("error.forbiddenUpload"));
  }
  const text = await response.text();
  const data = text ? safeJson(text) : null;
  if (!response.ok) {
    throw new ApiError(response.status, data && (data.error || data.reason),
      (data && data.message) || text.slice(0, 200) || "HTTP " + response.status);
  }
  return data;
}

export const api = {
  info: () => request("/api/gm/info"),
  audit: (params) => request("/api/gm/audit?" + query(params)),
  // actor 模块额度的扩容记录（只读）：源头是游戏服写的 platform_gm.actor_permit_expansion_log。
  permitExpansions: (params) => request("/api/gm/actor-permits/expansions?" + query(params)),
  userItems: (userId) => request("/api/gm/users/" + encodeURIComponent(userId) + "/items"),
  grant: (body) => request("/api/gm/item-commands", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  command: (commandId) => request("/api/gm/item-commands/" + encodeURIComponent(commandId)),
  retry: (commandId) =>
    request("/api/gm/item-commands/" + encodeURIComponent(commandId) + "/retry", { method: "POST" }),
  unfinished: (limit = 100) => request("/api/gm/item-commands?limit=" + limit),
  configParams: (table) => request("/api/gm/config-params?" + query({ table })),
  overrideParam: (table, key, body) => request(
    "/api/gm/config-params/" + encodeURIComponent(table) + "/" + encodeURIComponent(key),
    { method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) },
  ),
  revokeParam: (table, key) => request(
    "/api/gm/config-params/" + encodeURIComponent(table) + "/" + encodeURIComponent(key),
    { method: "DELETE" },
  ),
  mails: (userId, limit = 50) => request("/api/gm/mails?" + query({ userId, limit })),
  mail: (outboxId) => request("/api/gm/mails/" + encodeURIComponent(outboxId)),
  sendMail: (body) => request("/api/gm/mails", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  sendDirectMail: (body) => request("/api/gm/mails/direct", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  sendBroadcastMail: (body) => request("/api/gm/mails/broadcasts", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  terminateBroadcast: (broadcastId) => request(
    "/api/gm/mails/broadcasts/" + encodeURIComponent(broadcastId) + "/terminate",
    { method: "POST" },
  ),
  mailZones: () => request("/api/gm/mails/broadcasts/zones"),
  mailUnits: () => request("/api/gm/mails/broadcasts/units"),
  withdrawMail: (outboxId) =>
    request("/api/gm/mails/" + encodeURIComponent(outboxId) + "/withdraw", { method: "POST" }),
  configTables: () => request("/api/gm/config-tables"),
  activateConfigTable: (snapshotId) => request(
    "/api/gm/config-tables/" + encodeURIComponent(snapshotId) + "/activate", { method: "POST" }),
  applyConfigTable: (snapshotId) => request(
    "/api/gm/config-tables/" + encodeURIComponent(snapshotId) + "/apply", { method: "POST" }),
  uploadConfigTables: (label, files) => {
    const form = new FormData();
    if (label) {
      form.append("label", label);
    }
    for (const file of files) {
      form.append("file", file, file.name);
    }
    return upload("/api/gm/config-tables", form);
  },
  // 战区工作台（默认关闭：gm.warzone.enabled=false 时这些路径 404）。
  // 承载方案的摘要与差异由后端按计算器同一口径重算，所以发布时不回传摘要。
  warZoneVersions: (purpose) =>
    request("/api/gm/warzone/" + encodeURIComponent(purpose) + "/versions"),
  warZonePlacement: (purpose, snapshotVersion) =>
    request("/api/gm/warzone/" + encodeURIComponent(purpose) + "/placement?"
      + query({ snapshotVersion })),
  warZoneNodes: (pool) => request("/api/gm/warzone/nodes?" + query({ pool })),
  warZoneLeases: (nodeId) => request("/api/gm/warzone/leases?" + query({ nodeId })),
  publishPlacement: (purpose, body) => request(
    "/api/gm/warzone/" + encodeURIComponent(purpose) + "/placement",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) },
  ),
  switchover: (purpose, snapshotVersion, groupIndex, body) => request(
    "/api/gm/warzone/" + encodeURIComponent(purpose) + "/" + encodeURIComponent(snapshotVersion)
      + "/shards/" + encodeURIComponent(groupIndex) + "/switchover",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) },
  ),
};

/** 把 ApiError 压成一句给 el-alert 的话。 */
export function describeError(error) {
  if (error instanceof ApiError) {
    return error.reason ? error.reason + "：" + error.message : error.message;
  }
  return String(error && error.message ? error.message : error);
}
