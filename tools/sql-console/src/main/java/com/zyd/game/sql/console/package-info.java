/**
 * <b>离线 SQL 控制台</b>：在本机 {@code 127.0.0.1} 起一个页面，连 MySQL / MariaDB 实例执行
 * SQL、看结果、导出 CSV。
 *
 * <h2>为什么在 tools/ 而不是 ops-toolkit</h2>
 * 它是「人坐在开发机或跳板机上点几下」的工具：不随发布件上线、不由游戏服调用。
 * 而 ops-toolkit 的脚本（探针、离线 DDL）要随发布件交付到生产机执行。
 * 判据与 {@code game-platform/docs/reference/development-index.md} 里 tools/ 的说明一致。
 *
 * <h2>只监听回环地址</h2>
 * 页面能对配置里的任意连接执行任意 SQL（含 {@code DELETE} / {@code DROP}），
 * 所以服务只绑定 {@code 127.0.0.1}，不做认证。不要把它改成对外监听，
 * 也不要把端口转发到共享网络 —— 需要远程使用时走受控隧道，并在前面自行加认证。
 *
 * <h2>状态文件</h2>
 * 连接配置与执行历史默认落在用户目录 {@code ~/.zyd-sql-console/}，可用 {@code --state} 改。
 * 口令默认以明文写进 {@code profiles.json}（与 ops-toolkit 的 credentials properties 同一种做法）；
 * 取消「记住口令」后只留在进程内存里，进程退出即丢。
 *
 * <h2>报告出口</h2>
 * 本模块的 {@code System.out} 是给使用者看的启动/提示信息，不是日志框架；
 * 单次执行的结论（语句数、行数、耗时、错误）走 HTTP 响应，落在页面上。
 */
package com.zyd.game.sql.console;
