/**
 * <b>游戏服作为互调服务端（入站方向）</b>：让别的进程按操作名调进来。
 *
 * <p><b>与 {@code gameserver.crossserver} 的分工</b>：那边是<b>出站</b>（游戏服调跨服，
 * {@code CrossServerGateway}）；这里是<b>入站</b>（跨服 / GM / 登录服调游戏服）。
 * 两侧共用 {@code server-rpc} 的 {@code peer} 协议（操作名 + 上下文 + 字节负载）——
 * 用户 2026-11-09 的口径是「方向不固定，同一套调用机制」，所以这里<b>不含任何业务字段</b>。
 *
 * <p><b>生命周期</b>：由 {@code com.zyd.game.gameserver.runtime.EngineRuntimeExtension} 的
 * {@code init()} / {@code destroy()} 起停（在跨服网关之后起、之前停：入站处理器可能要用出站网关）。
 * 默认<b>关闭</b>：{@code -Dcom.zyd.game.peer.serviceConfigPath} 未设置时不监听，只打一行 INFO。
 *
 * <p><b>业务怎么加操作</b>：在引擎初始化期间调 {@code PeerOperations.register(名字, 处理器)}；
 * 服务启动之后登记会抛（服务定义已固定，晚登记不会生效，而对端只会看到 {@code UNSUPPORTED}）。
 *
 * <p><b>边界</b>：本服务<b>不做鉴权</b>，与仓库其它 RPC 一样只对内（明文默认）；要限制来源用防火墙，
 * 要认证用 {@code RpcServer.startWithInterceptors} 加拦截器。端口必须由部署方显式给 ——
 * 没有默认值，因为「接到本该发给别的进程的调用」比启动失败难查得多。
 */
package com.zyd.game.gameserver.peer;
