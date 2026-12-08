package com.zyd.game.engine.handler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * P0-6：{@link ProtoResourceLoadState} 的批次去重语义。
 *
 * <h2>它守的是什么</h2>
 * 引擎默认同时启用两个 CmdPb 处理器（带序号 / 不带序号），它们从同一组系统属性读 proto 路径。
 * 去重的判据是「同一批次里同一个 key 只有第一个申请者会真正加载」；
 * 而「第二次 reload_proto」必须重新加载（文件可能已经变了）—— 那由
 * {@code MessageHandlerFactory.reload()} 调 {@code beginBatch()} 保证。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code tryClaim} 的 {@code claimedKeys.add} 改成恒返回 {@code true}，
 * {@link #sameKeyIsClaimedOnlyOncePerBatch()} 失败。
 */
public class ProtoResourceLoadStateTest {

    @Test
    public void sameKeyIsClaimedOnlyOncePerBatch() {
        ProtoResourceLoadState state = new ProtoResourceLoadState();
        state.beginBatch();

        assertTrue("本批次第一个申请者必须拿到加载权", state.tryClaim("desc|mapping"));
        assertFalse("同一批次里同一个 key 的第二个申请者必须被拒绝（否则两个 CmdPb 处理器会各解析一遍）",
                state.tryClaim("desc|mapping"));
        assertEquals("本批次实际加载次数必须是 1", 1, state.claimsThisBatch());
    }

    @Test
    public void differentKeysAreClaimedIndependently() {
        ProtoResourceLoadState state = new ProtoResourceLoadState();
        state.beginBatch();

        assertTrue(state.tryClaim("descA|mapA"));
        assertTrue("不同路径必须各自加载（将来两个 CmdPb 处理器配不同路径时语义仍然正确）",
                state.tryClaim("descB|mapB"));
        assertFalse(state.tryClaim("descA|mapA"));
        assertEquals(2, state.claimsThisBatch());
    }

    @Test
    public void beginBatchAllowsLoadingAgain() {
        ProtoResourceLoadState state = new ProtoResourceLoadState();
        state.beginBatch();
        assertTrue(state.tryClaim("desc|mapping"));
        assertFalse(state.tryClaim("desc|mapping"));

        // 新批次 = 新的 reload_proto：必须允许重新读盘，否则这个命令会变成空操作。
        state.beginBatch();
        assertTrue("新批次必须允许同一个 key 再次加载", state.tryClaim("desc|mapping"));
        assertEquals("新批次的加载次数从头计", 1, state.claimsThisBatch());
    }
}
