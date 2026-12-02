// 运行时配置：部署到静态托管 / nginx 之后直接改这个文件即可，不需要重新构建。
//
// window.__GM_API_BASE__ 是 GM 后端的基地址，例如：
//   window.__GM_API_BASE__ = "https://gm-api.example.com";
// 留空表示「前端与后端同源」—— 由反向代理把 /api 与 /actuator 转发到 GM 后端，
// 这是默认部署方式，也是唯一不需要配后端 CORS 的方式。
//
// 前后端不同来源时必须同时做两件事：
//   1. 这里填后端的完整来源（协议 + 主机 + 端口，不要带路径）；
//   2. 后端 gm.security.cors.allowed-origins 列出这个前端的来源，否则请求会被 CORS 拒绝（403）。
window.__GM_API_BASE__ = "";
