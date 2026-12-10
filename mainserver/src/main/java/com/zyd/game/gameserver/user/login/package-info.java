/**
 * <b>登录注册链路（登录参数 / 注册驱动 / 注册主体）</b>：从 {@code user} 包拆出来的第四个叶子功能。
 *
 * <p><b>职责（一次登录经过这里的三段）</b>：
 * <ol>
 *   <li><b>参数</b>：{@code UserLoginParam}（抽象）+ {@code UserLoginParam4Normal} /
 *       {@code UserLoginParam4Test} —— 正常玩家 / 测试账号两种来源的登录入参，
 *       各自带自己的校验与建号策略。</li>
 *   <li><b>驱动</b>：{@code LocalRegisterDriver} 把「这条会话该不该注册、注册完回什么」包成
 *       {@code LoginRegisterPlan}，投到<b>该会话的 lane</b> 上执行（{@code registerOnLane}）。
 *       不在 IO 线程上跑注册，避免一次查库把整个 reactor 卡住。</li>
 *   <li><b>注册主体</b>：{@code AbstractLoginRegistrar} 及其子类
 *       {@code RealUserLoginRegistrar} 负责「取/建 User、顶号判定、置已验证、
 *       发登录回包、派发事件」；{@code LoginSessionHandle} 是这层用的会话句柄。</li>
 * </ol>
 *
 * <p><b>2026-11-16 删掉的外部路径</b>：假人登录（{@code GlobalFake...} / {@code LocalFake...}）、
 * {@code UserLoginParam4Fake}、{@code DefaultJobSessionIdentifier}、
 * {@code LocalUserSerializableJob4CloseSession} 与 userjob 的注册会话接口一起退出 ——
 * 登录只剩「引擎 lane」这一条路。
 *
 * <p><b>边界</b>：本包<b>不做</b>三件事 —— 不决定「登录该不该被拒」（那是 {@code UserHandler} 的
 * 账号状态检查）、不写用户表（{@code UserDAO}）、不管会话怎么关（{@code compat/SessionCloser}）。
 * 这里只负责「把一次登录请求变成『已注册』或一个失败原因」。
 *
 * <p><b>并发</b>：注册一律走 lane（{@code registerOnLane}），同一会话的登录请求因此天然串行。
 * <b>不要</b>为了省一次派发而在 IO 线程上直接调 {@code registerLocally} —— 那里会查库。
 *
 * <p><b>可丢 / 不可丢</b>：{@code UserLoginParam} 是<b>可丢</b>的（丢了让玩家重登一次）；
 * 注册一旦开始就<b>不可丢</b> —— 丢了会留下「会话已置已验证、但 User 没建好」的半成品，
 * 表现为「玩家卡在登录中」。
 */
package com.zyd.game.gameserver.user.login;
