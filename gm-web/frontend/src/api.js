/**
 * GM 后端的 HTTP 客户端。
 *
 * <p>前端（gm-web）与后端（gm）是**两个部署件**：页面由静态托管 / nginx 提供，接口在另一个来源。
 * 认证走**服务端会话**（表单登录）：凭据只发送一次给 {@code POST /api/gm/login}，
 * 之后靠 {@code JSESSIONID} cookie 识别操作员。前端不再保存口令或 Basic 头。
 *
 * <p><b>CSRF</b>：会话 cookie 会被浏览器自动携带，所以写请求必须带 CSRF 令牌。
 * 令牌在 {@code XSRF-TOKEN} cookie 里（非 HttpOnly，脚本可读），回传到
 * {@code X-XSRF-TOKEN} 头。登录会轮换令牌，所以登录前后都要 GET {@code /api/gm/csrf}。
 *
 * <p><b>跨域</b>：同站跨源部署时 cookie 用默认的 {@code SameSite=Lax}；
 * 所有请求都带 {@code credentials: "include"}，后端 CORS 必须显式允许来源与凭据。
 */

import { t } from "./i18n.js";

/** 后端基地址：优先读部署目录里的 config.js（改配置不用重新构建），其次构建期变量，最后同源。 */
export function apiBase() {
  const runtime = typeof window !== "undefined" ? window.__GM_API_BASE__ : "";
  const buildTime = import.meta.env?.VITE_GM_API_BASE || "";
  return String(runtime || buildTime || "").replace(/\/+$/, "");
}

function url(path) {
  return apiBase() + path;
}

const CSRF_COOKIE = "XSRF-TOKEN";
const CSRF_HEADER = "X-XSRF-TOKEN";

function readCookie(name) {
  if (typeof document === "undefined") {
    return "";
  }
  const prefix = name + "=";
  for (const part of document.cookie.split(";")) {
    const trimmed = part.trim();
    if (trimmed.startsWith(prefix)) {
      return decodeURIComponent(trimmed.slice(prefix.length));
    }
  }
  return "";
}

// 登录态只在前端内存里表示；刷新页面后由 /api/gm/info 的结果（401 或 200）决定是否已登录。
let authenticated = false;

export function hasCredentials() {
  return authenticated;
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
  const method = (options.method || "GET").toUpperCase();
  if (method !== "GET" && method !== "HEAD" && method !== "OPTIONS") {
    const token = readCookie(CSRF_COOKIE);
    if (token) {
      headers[CSRF_HEADER] = token;
    }
  }
  let response;
  try {
    response = await fetch(url(path), { ...options, headers, credentials: "include" });
  } catch (e) {
    throw new ApiError(0, "NETWORK", t("error.network", { msg: e.message }));
  }
  if (response.status === 401) {
    authenticated = false;
    notifyUnauthorized();
    throw new ApiError(401, "UNAUTHENTICATED", t("error.unauthorized"));
  }
  if (response.status === 403) {
    // 跨域被拒时后端也回 403（Invalid CORS request / CSRF 校验失败），提示要同时覆盖几种可能。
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
  const token = readCookie(CSRF_COOKIE);
  if (token) {
    headers[CSRF_HEADER] = token;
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
    authenticated = false;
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

/** 读取当前 CSRF 令牌，同时让后端在 cookie 缺失时种下新令牌。 */
async function refreshCsrf() {
  const response = await fetch(url("/api/gm/csrf"), { credentials: "include" });
  if (!response.ok) {
    throw new ApiError(response.status, "CSRF_UNAVAILABLE",
      "获取安全令牌失败：HTTP " + response.status);
  }
}

export async function login(username, password) {
  await refreshCsrf();
  const body = new URLSearchParams({ username, password: password });
  await request("/api/gm/login", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: body.toString(),
  });
  await refreshCsrf();
  authenticated = true;
}

export async function logout() {
  try {
    if (readCookie(CSRF_COOKIE)) {
      await request("/api/gm/logout", { method: "POST" });
    }
  } finally {
    authenticated = false;
  }
}

export const api = {
  info: () => request("/api/gm/info"),
  audit: (params) => request("/api/gm/audit?" + query(params)),
  // actor 模块额度的扩容记录（只读）：源头是游戏服写的 platform_gm.actor_permit_expansion_log。
  permitExpansions: (params) => request("/api/gm/actor-permits/expansions?" + query(params)),
  userItems: (userId) => request("/api/gm/users/" + encodeURIComponent(userId) + "/items"),
  previewGrant: (body) => request("/api/gm/item-commands/preview", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  confirmGrant: (commandId, previewDigest) =>
    request("/api/gm/item-commands/" + encodeURIComponent(commandId) + "/confirm", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ previewDigest }),
    }),
  command: (commandId) => request("/api/gm/item-commands/" + encodeURIComponent(commandId)),
  retry: (commandId) =>
    request("/api/gm/item-commands/" + encodeURIComponent(commandId) + "/retry", { method: "POST" }),
  unfinished: (limit = 100) => request("/api/gm/item-commands?limit=" + limit),
  // 审批（C3）：队列带命令全文；批准/否决需要 GM_APPROVER 角色，且审批人不能是发起人。
  approvalQueue: (limit = 100) =>
    request("/api/gm/approval-queue?limit=" + limit),
  approve: (commandId, reason) =>
    request("/api/gm/item-commands/" + encodeURIComponent(commandId) + "/approve", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    }),
  reject: (commandId, reason) =>
    request("/api/gm/item-commands/" + encodeURIComponent(commandId) + "/reject", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    }),
  // 批量批准/否决（C5）：整批全或无 —— 集合里任一条已不是待审（别人批过、被撤回、摘要变了）
  // 就整批拒绝，不写任何证据。后端上限 50 条。
  approveBatch: (commandIds, reason) =>
    request("/api/gm/item-commands/approve-batch", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ commandIds, reason }),
    }),
  rejectBatch: (commandIds, reason) =>
    request("/api/gm/item-commands/reject-batch", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ commandIds, reason }),
    }),
  // 撤回（作废）：只有发起人能撤回自己仍待审批的命令；审批人应改用否决。
  supersede: (commandId, reason) =>
    request("/api/gm/item-commands/" + encodeURIComponent(commandId) + "/supersede", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ reason }),
    }),
  approvalRules: () => request("/api/gm/approval-rules"),
  // 风控审核台（默认关闭：gm.risk.enabled=false 时全部 404）。
  // 读要 GM_VIEWER，写要 GM_OPERATOR；实体类型短码 a=账号 d=设备 i=IP u=玩家。
  riskOverview: (recentLimit = 20) => request("/api/gm/risk/overview?recentLimit=" + recentLimit),
  riskStats: (windowHours = 24) => request("/api/gm/risk/stats?windowHours=" + windowHours),
  enqueueRiskReview: (body) => request("/api/gm/risk/reviews", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  riskReviews: (params = {}) => request("/api/gm/risk/reviews?" + query(params)),
  decideRiskReview: (reviewId, body) => request(
    "/api/gm/risk/reviews/" + encodeURIComponent(reviewId) + "/decide",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) },
  ),
  riskAction: (body) => request("/api/gm/risk/actions", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  riskActionBatch: (body) => request("/api/gm/risk/actions/batch", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  riskHistory: (entityType, entityId, limit = 50) => request(
    "/api/gm/risk/entities/" + encodeURIComponent(entityType) + "/" + encodeURIComponent(entityId)
      + "/history?limit=" + limit),
  riskWhitelist: (limit = 100) => request("/api/gm/risk/whitelist?limit=" + limit),
  addRiskWhitelist: (body) => request("/api/gm/risk/whitelist", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  revokeRiskWhitelist: (whitelistId, reason) => request(
    "/api/gm/risk/whitelist/" + encodeURIComponent(whitelistId) + "/revoke",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ reason }) },
  ),
  riskDenies: (limit = 100) => request("/api/gm/risk/denies?limit=" + limit),
  denyRiskLogin: (body) => request("/api/gm/risk/denies", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  allowRiskLogin: (body) => request("/api/gm/risk/denies/allow", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  // 申诉：玩家对处置的申辩。接受会解除生效中的登录拒绝，驳回只留证据。
  riskAppeals: (params = {}) => request("/api/gm/risk/appeals?" + query(params)),
  fileRiskAppeal: (body) => request("/api/gm/risk/appeals", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  decideRiskAppeal: (appealId, body) => request(
    "/api/gm/risk/appeals/" + encodeURIComponent(appealId) + "/decide",
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) },
  ),
  exportApprovalRules: async () => {
    const response = await fetch(url("/api/gm/approval-rules/export"), { credentials: "include" });
    if (!response.ok) {
      throw new ApiError(response.status, "EXPORT_FAILED", "导出失败：HTTP " + response.status);
    }
    return response.text();
  },
  importApprovalRules: (text) =>
    request("/api/gm/approval-rules/import", {
      method: "POST",
      headers: { "Content-Type": "text/plain" },
      body: text,
    }),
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
  // 跨服匹配队列只读查询（默认关闭：gm.crossserver.enabled=false 时这些路径 404）。
  // 只读：不改队列；房间 / 分片承载看战区工作台。
  crossServerQueues: () => request("/api/gm/crossserver/match/queues"),
  crossServerQueueEntries: (key, limit) =>
    request("/api/gm/crossserver/match/queues/entries?" + query({ key, limit })),
  // 客户端资源发布（默认关闭：gm.asset-release.enabled=false 时这些路径 404）。
  // 只改「组 → buildId」指针，不搬资源：回滚就是把组指回旧版本。
  assetReleaseMatrix: () => request("/api/gm/asset-release/matrix"),
  assetReleaseJournal: (limit = 50) => request("/api/gm/asset-release/journal?limit=" + limit),
  promoteAssetRelease: (body) => request("/api/gm/asset-release/promote", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  // 灰度观测看板（S1）：读走 GM_VIEWER，回滚写操作要求 GM_OPERATOR 且后端写审计。
  canaryDashboard: (windowHours = 24) => request("/api/gm/canary/dashboard?windowHours=" + windowHours),
  rollbackCanaryLogin: (body) => request("/api/gm/canary/rollback/login", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
  rollbackCanaryAsset: (body) => request("/api/gm/canary/rollback/asset", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }),
};

/** 把 ApiError 压成一句给 el-alert 的话。 */
export function describeError(error) {
  if (error instanceof ApiError) {
    return error.reason ? error.reason + "：" + error.message : error.message;
  }
  return String(error && error.message ? error.message : error);
}
