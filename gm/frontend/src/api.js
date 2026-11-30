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
  let response;
  try {
    // credentials: same-origin —— Basic 凭据由浏览器在同源请求里自动带上
    //（前提是页面本身受同一套 Basic 保护：导航到 / 时浏览器弹一次口令框）。
    response = await fetch(path, { credentials: "same-origin", ...options });
  } catch (e) {
    throw new ApiError(0, "NETWORK", "连不上 GM 进程：" + e.message);
  }
  if (response.status === 401) {
    throw new ApiError(401, "UNAUTHENTICATED",
      "未授权：刷新页面会重新弹口令框；也可用带凭据的地址访问一次");
  }
  if (response.status === 403) {
    throw new ApiError(403, "FORBIDDEN", "角色不足：这个操作需要对应角色（发放需要 GM_OPERATOR）");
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

export const api = {
  info: () => request("/api/gm/info"),
  audit: (params) => request("/api/gm/audit?" + query(params)),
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
};

/** 把 ApiError 压成一句给 el-alert 的话。 */
export function describeError(error) {
  if (error instanceof ApiError) {
    return error.reason ? error.reason + "：" + error.message : error.message;
  }
  return String(error && error.message ? error.message : error);
}
