package com.zyd.game.engine.transport;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.session.SessionIdentifier;

import io.netty.buffer.ByteBuf;

/**
 * 守住 {@code TransportManager.sendResponse} 在"<b>一个引擎都没有</b>"时的两种处置（2026-10-14）。
 *
 * <p>
 * <b>为什么要分开</b>：这两种情况的正确行为相反，而改造前它们共用一条 WARN —— 于是真正危险的
 * 那种（编程错误）只留下一行日志，表现是"客户端什么都收不到"，与"处理器没回包"完全一样，
 * 排查方向全错（写多引擎用例时实测踩到：用例自己 {@code new} 了一个 {@code TransportManager}，
 * 而回包走的是引擎持有的那个实例）。
 * <ul>
 * <li><b>不在命令链上的实例</b>：向它发响应永远到不了对端 → <b>抛</b>，并指路
 * （{@code engine.getTransportManager()}）；</li>
 * <li><b>链上实例但传输层还没启动</b>：合法中间状态（端口没绑就没有请求）→ 只告警，不抛。</li>
 * </ul>
 * 其他方法（{@code getSession} / {@code closeSessionAsyn} / 两个计数）<b>不</b>抛：它们的"空"是
 * 正常结果（会话可能只是已关闭），只有 {@code sendResponse} 会真的丢数据 —— 这条边界写在
 * {@link TransportManager#sendResponse} 的注释里。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code sendResponse} 里那段
 * {@code server.getTransportManager() != this} 的判断删掉（回到"两种情况共用一条 WARN"）→
 * {@link #sendResponseOnAnInstanceThatIsNotOnTheCommandChainFailsLoudly()} 失败（本该抛，实际静默返回）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；只构造引擎、不执行任何阶段（不绑端口、不碰配置与 actor）。
 */
public class TransportManagerSendResponseTest {

    /**
     * 不在命令链上的实例：必须<b>抛</b>，而不是打一行 WARN 就把响应丢掉。
     */
    @Test
    public void sendResponseOnAnInstanceThatIsNotOnTheCommandChainFailsLoudly() {
        GameServerEngine engine = new GameServerEngine();
        TransportManager notOnTheCommandChain = new TransportManager(engine);

        try {
            notOnTheCommandChain.sendResponse(new ProbeResponse(), new ProbeSession(1));
            fail("向\"不在命令链上\"的 TransportManager 发响应必须抛 IllegalStateException："
                    + "否则响应被静默丢弃，现象与\"处理器没回包\"一模一样");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指路（用 engine.getTransportManager() 取链上实例）：" + e.getMessage(),
                    e.getMessage().contains("getTransportManager"));
            assertTrue("异常消息必须带上被丢掉的收件人数：" + e.getMessage(),
                    e.getMessage().contains("1 个收件人"));
        }
    }

    /**
     * 链上实例、但传输层还没启动：合法中间状态，只告警、不抛。
     * <p>
     * 这条守的是"别把上面那条修过头"：端口没绑就没有请求，也就不该有响应 —— 但启动期/关服期的
     * 定时任务或观察者钩子可能调用它，把一次"没人收"升级成异常会让关服路径多出一种失败。
     */
    @Test
    public void sendResponseBeforeTransportStartedOnlyWarns() {
        GameServerEngine engine = new GameServerEngine();

        engine.getTransportManager().sendResponse(new ProbeResponse(), new ProbeSession(1));
    }

    /** 只满足签名的最小响应：本用例走不到序列化（那需要引擎与端口）。 */
    private static final class ProbeResponse extends Response {
        @Override
        public byte getMessageType() {
            return 99;
        }

        @Override
        protected int estimateDataLength() {
            return 0;
        }

        @Override
        protected void writeTo(ByteBuf output) {
        }
    }

    /** 最小会话标识（测试树里没有现成的实现，{@code SessionImpl} 是抽象类且要 Netty Channel）。 */
    private static final class ProbeSession implements SessionIdentifier {
        private final int sessionIdKey;

        private ProbeSession(int sessionIdKey) {
            this.sessionIdKey = sessionIdKey;
        }

        @Override
        public Integer getSessionIdKey() {
            return sessionIdKey;
        }

        @Override
        public long getRegisterTimeNS() {
            return 0;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public boolean identifierEquals(SessionIdentifier identifier) {
            return identifier == this;
        }
    }
}
