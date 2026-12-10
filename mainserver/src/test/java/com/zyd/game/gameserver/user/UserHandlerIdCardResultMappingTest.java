package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.idcard.ValidateResult;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 实名核验结果到客户端结果码的映射（{@link UserHandler#isValidatePassed} /
 * {@link UserHandler#toFailureResult}）。
 *
 * <h2>为什么需要这条用例（2026-12-07）</h2>
 * 原先 {@code handleIdCardAuth} 用五个并列的 {@code if} 做映射，漏了
 * {@link ValidateResult#UN_DEFINE_THIRD_SERVICE_RESULT} 与
 * {@link ValidateResult#VALIDATOR_INNER_ERROR}，这两个取值会<b>落到写身份证的成功路径</b>：
 * 没配 {@code IdCardValidatorURL} 时 {@code VALIDATOR_INNER_ERROR} 就会触发，表现为
 * 「没核验也认证成功」。这是失败开放，客户端与运维都看不出来，所以把它钉成断言。
 *
 * <h2>钉住的三条</h2>
 * <ol>
 *   <li>只有 {@link ValidateResult#ID_CARD_CORRECT} 算通过（{@code null} 也不算）；</li>
 *   <li>其余每个取值都映射到<b>非成功</b>码，且具体取值符合约定；</li>
 *   <li>{@code handleIdCardAuth} 必须走「先判定、再映射」的守卫，不得回到逐值 {@code if} 链
 *       —— 逐值链的默认行为是落进成功路径。</li>
 * </ol>
 *
 * <h2>为什么第 3 条是源码断言而不是行为用例</h2>
 * {@code handleIdCardAuth} 需要真实 {@code User}（{@code UserData.getUserData} 会查用户数据），
 * 在本模块的单元测试里起不来；而缺陷恰恰在「调用点怎么组织分支」上，只测纯函数挡不住
 * 「把守卫改回逐值 if」。同模块的 {@code UserLoginLaneOnlyTest} 也是同一做法。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link UserHandler#toFailureResult} 里 {@code UN_DEFINE_THIRD_SERVICE_RESULT} /
 * {@code VALIDATOR_INNER_ERROR} 两个分支改成返回 {@code SUCCESS}（模拟原来的落穿），
 * {@link #everyFailureValueMapsToNonSuccessCode()} 与
 * {@link #eachFailureValueKeepsItsAgreedCode()} 会红；把 {@link UserHandler#isValidatePassed}
 * 改成恒 {@code true}，{@link #onlyCorrectResultPasses()} 会红；把 {@code handleIdCardAuth}
 * 改回逐值 if 链，{@link #handleIdCardAuthUsesTheGuardedPath()} 会红。
 */
public class UserHandlerIdCardResultMappingTest {

    @Test
    public void onlyCorrectResultPasses() {
        for (ValidateResult value : ValidateResult.values()) {
            assertEquals("只有 ID_CARD_CORRECT 算通过：" + value,
                    value == ValidateResult.ID_CARD_CORRECT,
                    UserHandler.isValidatePassed(value));
        }
        assertFalse("null 必须视为不通过（失败关闭）", UserHandler.isValidatePassed(null));
    }

    @Test
    public void eachFailureValueKeepsItsAgreedCode() {
        assertEquals("姓名或身份证错误", 2034,
                UserHandler.toFailureResult(ValidateResult.NAME_OR_ID_CARD_ERROR).getId());
        assertEquals("身份证不存在", 2032,
                UserHandler.toFailureResult(ValidateResult.ID_CARD_NOT_EXISTS).getId());
        assertEquals("参数错误", 20,
                UserHandler.toFailureResult(ValidateResult.PARAM_ERROR).getId());
        assertEquals("第三方服务请求失败", 2033,
                UserHandler.toFailureResult(ValidateResult.THIRD_SERVICE_POST_FAIL).getId());
        assertEquals("核验过程抛异常", 33,
                UserHandler.toFailureResult(ValidateResult.ID_CARD_VALIDATE_EXCEPTION).getId());
        assertEquals("第三方返回结构看不懂应按「第三方请求失败」回，不能让用户去改资料", 2033,
                UserHandler.toFailureResult(ValidateResult.UN_DEFINE_THIRD_SERVICE_RESULT).getId());
        assertEquals("没配核验地址是服务端问题，应按 EXCEPTION 回", 33,
                UserHandler.toFailureResult(ValidateResult.VALIDATOR_INNER_ERROR).getId());
    }

    @Test
    public void everyFailureValueMapsToNonSuccessCode() {
        for (ValidateResult value : ValidateResult.values()) {
            if (value == ValidateResult.ID_CARD_CORRECT) {
                continue;
            }
            ResultConst mapped = UserHandler.toFailureResult(value);
            assertNotNull("未映射的核验结果会落到成功路径：" + value, mapped);
            assertFalse("失败结果不能映射成成功码：" + value, mapped.isSuccess());
        }
        assertEquals("null 按服务端异常处理", 33, UserHandler.toFailureResult(null).getId());
    }

    @Test
    public void correctIsRejectedAsFailureCode() {
        try {
            UserHandler.toFailureResult(ValidateResult.ID_CARD_CORRECT);
            fail("ID_CARD_CORRECT 不是失败结果，传进来应当当场抛（否则调用方可能把通过当失败回给客户端）");
        } catch (IllegalArgumentException expected) {
            assertTrue("异常消息要指明是 ID_CARD_CORRECT：" + expected.getMessage(),
                    expected.getMessage().contains("ID_CARD_CORRECT"));
        }
    }

    @Test
    public void handleIdCardAuthUsesTheGuardedPath() throws IOException {
        String body = handleIdCardAuthBody();
        assertTrue("成功路径必须由 !isValidatePassed(validateResult) 守卫，实际片段：" + body,
                body.contains("if (!isValidatePassed(validateResult))"));
        assertFalse("不得回到逐值 if 链：漏一个取值就会静默落进写身份证的成功路径，实际片段：" + body,
                body.contains("validateResult == ValidateResult."));
    }

    private static String handleIdCardAuthBody() throws IOException {
        Path file = Paths.get("src", "main", "java", "com", "zyd", "game", "gameserver", "user",
                "UserHandler.java");
        if (!Files.isRegularFile(file)) {
            fail("找不到源文件：" + file.toAbsolutePath() + "（surefire 的工作目录应当是模块根）");
        }
        String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        int start = source.indexOf("IdCardAuthResult handleIdCardAuth(");
        int end = source.indexOf("ResultConst handlerUserBehavior(", start);
        if (start < 0 || end <= start) {
            fail("源码里找不到 handleIdCardAuth 到 handlerUserBehavior 之间的片段");
        }
        return source.substring(start, end);
    }
}
