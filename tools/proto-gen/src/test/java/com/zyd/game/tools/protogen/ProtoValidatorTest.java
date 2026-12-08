package com.zyd.game.tools.protogen;

import org.junit.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 校验规则的验收：成对关系（req / resp / oneway / push）与跨文件 cmd 重号。
 *
 * <p>
 * 这些规则挡的都是「运行期静默失败」：漏回包的表现是「点了没反应」，
 * 重号的表现是「后加载的协议静默接管同一个 cmd」。两者都不会抛异常，
 * 所以必须在生成期用一条可读的失败拦住。
 */
public class ProtoValidatorTest {

    @Test
    public void validPairPasses() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "0_0", "LoginRequest"),
                entry(ProtoSpec.Kind.RESPONSE, "0_0", "LoginResponse"),
                entry(ProtoSpec.Kind.PUSH, "0_A", "KickOutNotify"))), problems);
        assertTrue("合法协议不该有问题: " + problems, problems.isEmpty());
    }

    @Test
    public void requestWithoutResponseIsRejected() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "0_0", "LoginRequest"))), problems);
        assertOneProblem(problems, "没有对应的 @resp");
    }

    @Test
    public void responseWithoutRequestIsRejected() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.RESPONSE, "0_0", "LoginResponse"))), problems);
        assertOneProblem(problems, "没有对应的 @req");
    }

    @Test
    public void onewayWithoutResponsePasses() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST_ONEWAY, "0_5", "Heartbeat"))), problems);
        assertTrue("单向请求不要求回包: " + problems, problems.isEmpty());
    }

    @Test
    public void onewayWithResponseIsRejected() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST_ONEWAY, "0_5", "Heartbeat"),
                entry(ProtoSpec.Kind.RESPONSE, "0_5", "HeartbeatAck"))), problems);
        assertHasProblemContaining(problems, "@req-oneway 与 @resp");
    }

    @Test
    public void pushWithRequestIsRejected() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "0_A", "FakeRequest"),
                entry(ProtoSpec.Kind.RESPONSE, "0_A", "FakeResponse"),
                entry(ProtoSpec.Kind.PUSH, "0_A", "Notify"))), problems);
        assertHasProblemContaining(problems, "与同文件的上行标签冲突");
    }

    @Test
    public void duplicateCmdAcrossFilesIsRejected() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(
                spec("a.proto",
                        entry(ProtoSpec.Kind.REQUEST, "90_1_0", "ARequest"),
                        entry(ProtoSpec.Kind.RESPONSE, "90_1_0", "AResponse")),
                spec("b.proto",
                        entry(ProtoSpec.Kind.REQUEST, "90_1_0", "BRequest"),
                        entry(ProtoSpec.Kind.RESPONSE, "90_1_0", "BResponse"))), problems);
        assertHasProblemContaining(problems, "重复声明");
    }

    @Test
    public void cmdsAreCaseSensitive() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(
                spec("a.proto",
                        entry(ProtoSpec.Kind.REQUEST, "0_A", "ARequest"),
                        entry(ProtoSpec.Kind.RESPONSE, "0_A", "AResponse")),
                spec("b.proto",
                        entry(ProtoSpec.Kind.REQUEST, "0_a", "BRequest"),
                        entry(ProtoSpec.Kind.RESPONSE, "0_a", "BResponse"))), problems);
        assertTrue("0_A 与 0_a 是两个不同的 cmd: " + problems, problems.isEmpty());
    }

    @Test
    public void duplicateCmdWithinSameFileIsRejected() {
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validate(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "0_0", "First"),
                entry(ProtoSpec.Kind.REQUEST, "0_0", "Second"),
                entry(ProtoSpec.Kind.RESPONSE, "0_0", "FirstResp"))), problems);
        assertHasProblemContaining(problems, "出现了两次");
    }

    private static ProtoSpec spec(String fileName, ProtoSpec.Entry... entries) {
        ProtoSpec spec = new ProtoSpec(Path.of(fileName), Path.of("."));
        spec.descriptorFileName = fileName;
        spec.packageName = "com.zyd.game.gameserver.user";
        for (ProtoSpec.Entry entry : entries) {
            spec.entries.add(entry);
        }
        return spec;
    }

    private static ProtoSpec.Entry entry(ProtoSpec.Kind kind, String cmd, String message) {
        return new ProtoSpec.Entry(kind, cmd, message, "");
    }

    private static void assertOneProblem(List<ProtoProblem> problems, String keyword) {
        assertEquals("应当正好一条问题: " + problems, 1, problems.size());
        assertTrue("问题信息里应包含「" + keyword + "」: " + problems.get(0),
                problems.get(0).toString().contains(keyword));
    }

    private static void assertHasProblemContaining(List<ProtoProblem> problems, String keyword) {
        for (ProtoProblem problem : problems) {
            if (problem.toString().contains(keyword)) {
                return;
            }
        }
        throw new AssertionError("没有包含「" + keyword + "」的问题: " + problems);
    }
}
