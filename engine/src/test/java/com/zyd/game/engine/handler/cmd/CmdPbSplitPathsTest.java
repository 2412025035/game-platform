package com.zyd.game.engine.handler.cmd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * {@link CmdPbMessageHandler#splitPaths(String)} 的拆分语义（2026-11-23 加）。
 *
 * <h2>为什么这条必须有用例</h2>
 * 它是「外部协议资源 + 本工程自有协议资源同时生效」的唯一入口：两个 {@code -D} 各写多个
 * 路径，由这里拆分后<b>一次性</b>交给 {@code loadFiles}。拆错的两种表现都不会抛异常：
 * <ul>
 *   <li>把整串当成一个路径 → 描述符池空、映射池空，症状是 {@code NOT EXIST cmd2Msg mapping! cmd=0_0}；</li>
 *   <li>按 {@code ,} 拆 → {@code D:\a,b\x.ds} 这种合法 Windows 路径被拆坏。</li>
 * </ul>
 *
 * <p>空段（首尾多写一个分号、{@code a;;b}）必须被忽略：启动脚本里拼接路径时很容易多出一个分号，
 * 而「多一个分号就起不来」是那种排查起来最费劲的失败 —— 报错指向路径不存在，
 * 没人会想到是空段。
 */
public class CmdPbSplitPathsTest {

    @Test
    public void singlePathStaysSingle() {
        assertArrayEquals(new String[] { "D:\\protoc\\out\\a.ds" },
                CmdPbMessageHandler.splitPaths("D:\\protoc\\out\\a.ds"));
    }

    @Test
    public void multiplePathsAreSplitOnSemicolonAndTrimmed() {
        assertArrayEquals(new String[] { "D:\\ext\\a.ds", "G:\\game-platform\\proto\\ds" },
                CmdPbMessageHandler.splitPaths("D:\\ext\\a.ds; G:\\game-platform\\proto\\ds "));
    }

    @Test
    public void emptySegmentsAreIgnored() {
        assertArrayEquals("首尾与中间的空段都不算配置错误（脚本拼路径时很容易多一个分号）",
                new String[] { "a.ds", "b.ds" },
                CmdPbMessageHandler.splitPaths(";a.ds;;b.ds;"));
    }

    @Test
    public void commaIsNotASeparatorBecauseWindowsPathsContainIt() {
        assertArrayEquals("逗号不是分隔符：D:\\a,b\\x.ds 是合法路径，按逗号拆会拆坏",
                new String[] { "D:\\a,b\\x.ds", "D:\\c\\y.ds" },
                CmdPbMessageHandler.splitPaths("D:\\a,b\\x.ds;D:\\c\\y.ds"));
    }

    @Test
    public void nullYieldsEmptyArray() {
        assertEquals(0, CmdPbMessageHandler.splitPaths(null).length);
    }

    @Test
    public void allBlankYieldsEmptyArray() {
        assertEquals("只有分号与空白时没有可用路径（构造期已校验原值非空，这里只保证不返回 null 元素）",
                0, CmdPbMessageHandler.splitPaths(" ; ; ").length);
    }
}
