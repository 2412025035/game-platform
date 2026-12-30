package com.zyd.game.tools.protogen;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 校验规则的验收：成对关系（req / resp / oneway / push）、跨文件 cmd 重号、
 * 字段号基线（S3 门禁）与 cmd 号段表登记。
 *
 * <p>
 * 这些规则挡的都是「运行期静默失败」：漏回包的表现是「点了没反应」，
 * 重号的表现是「后加载的协议静默接管同一个 cmd」。两者都不会抛异常，
 * 所以必须在生成期用一条可读的失败拦住。
 */
public class ProtoValidatorTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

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

    // ------------------------------------------------------------------ S3：字段号基线

    @Test
    public void baselineAcceptsAppendingNewField() throws IOException {
        Path root = newProtoRoot();
        ProtoSpec published = withFields(root.resolve("room/a.proto"),
                field("Msg", "roomId", 1, "string"), field("Msg", "seat", 2, "int32"));
        Path baseline = writeBaseline(root, published);

        ProtoSpec current = withFields(root.resolve("room/a.proto"),
                field("Msg", "roomId", 1, "string"), field("Msg", "seat", 2, "int32"),
                field("Msg", "route", 3, "string"));
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateBaseline(List.of(current), root, baseline, problems);

        assertTrue("只追加新字段号是唯一合法演进: " + problems, problems.isEmpty());
    }

    @Test
    public void baselineRejectsDeletedPublishedFieldWithLocation() throws IOException {
        Path root = newProtoRoot();
        ProtoSpec published = withFields(root.resolve("room/a.proto"),
                field("Msg", "roomId", 1, "string"), field("Msg", "legacyField", 3, "string"));
        Path baseline = writeBaseline(root, published);

        ProtoSpec current = withFields(root.resolve("room/a.proto"), field("Msg", "roomId", 1, "string"));
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateBaseline(List.of(current), root, baseline, problems);

        assertHasProblemContaining(problems, "已发布字段号不得删除");
        assertHasProblemContaining(problems, "room/a.proto");
        assertHasProblemContaining(problems, "Msg.legacyField #3");
    }

    @Test
    public void baselineRejectsRenamedOrReusedPublishedFieldNumber() throws IOException {
        Path root = newProtoRoot();
        ProtoSpec published = withFields(root.resolve("room/a.proto"), field("Msg", "legacyField", 3, "string"));
        Path baseline = writeBaseline(root, published);

        ProtoSpec current = withFields(root.resolve("room/a.proto"), field("Msg", "newField", 3, "string"));
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateBaseline(List.of(current), root, baseline, problems);

        assertHasProblemContaining(problems, "已发布字段号不得改名或复用");
        assertHasProblemContaining(problems, "Msg.legacyField #3");
    }

    @Test
    public void baselineRejectsChangedFieldType() throws IOException {
        Path root = newProtoRoot();
        ProtoSpec published = withFields(root.resolve("room/a.proto"), field("Msg", "seat", 2, "int32"));
        Path baseline = writeBaseline(root, published);

        ProtoSpec current = withFields(root.resolve("room/a.proto"), field("Msg", "seat", 2, "int64"));
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateBaseline(List.of(current), root, baseline, problems);

        assertHasProblemContaining(problems, "已发布字段号不得改类型");
        assertHasProblemContaining(problems, "int32");
    }

    @Test
    public void baselineRejectsChangedRepeatedness() throws IOException {
        Path root = newProtoRoot();
        ProtoSpec published = withFields(root.resolve("room/a.proto"), field("Msg", "userIds", 5, "repeated uint64"));
        Path baseline = writeBaseline(root, published);

        ProtoSpec current = withFields(root.resolve("room/a.proto"), field("Msg", "userIds", 5, "uint64"));
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateBaseline(List.of(current), root, baseline, problems);

        assertHasProblemContaining(problems, "已发布字段号不得改类型");
    }

    @Test
    public void baselineMissingIsRejected() throws IOException {
        Path root = newProtoRoot();
        ProtoSpec current = withFields(root.resolve("room/a.proto"), field("Msg", "roomId", 1, "string"));
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateBaseline(List.of(current), root, root.resolve("baseline/field-numbers.txt"), problems);

        assertHasProblemContaining(problems, "缺少字段号基线");
    }

    // ------------------------------------------------------------------ S3：cmd 号段表登记

    private static final String SEGMENT_TABLE = """
            | 第一段 | 归属 | 状态 |
            |---|---|---|
            | `0_*` | 既有客户端 | 已用，冻结 |
            | `2_*` | 通用房间框架 | 已用（`2_0`–`2_6`） |
            | `4_*` | 预留：第二款棋牌 | 未分配 |
            """;

    @Test
    public void registeredUsedSegmentPasses() throws IOException {
        Path readme = writeReadme(SEGMENT_TABLE);
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateCmdRegistry(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "2_0", "CreateRoomReq"),
                entry(ProtoSpec.Kind.RESPONSE, "2_0", "CreateRoomResp"))), readme, problems);

        assertTrue("号段已登记且已用应通过: " + problems, problems.isEmpty());
    }

    @Test
    public void unregisteredFirstSegmentIsRejected() throws IOException {
        Path readme = writeReadme(SEGMENT_TABLE);
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateCmdRegistry(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "A_0", "NewReq"),
                entry(ProtoSpec.Kind.RESPONSE, "A_0", "NewResp"))), readme, problems);

        assertHasProblemContaining(problems, "未在 proto/README.md 号段表登记");
    }

    @Test
    public void reservedSegmentIsRejectedUntilMarkedUsed() throws IOException {
        Path readme = writeReadme(SEGMENT_TABLE);
        List<ProtoProblem> problems = new ArrayList<>();
        ProtoValidator.validateCmdRegistry(List.of(spec("a.proto",
                entry(ProtoSpec.Kind.REQUEST, "4_1", "NewReq"),
                entry(ProtoSpec.Kind.RESPONSE, "4_1", "NewResp"))), readme, problems);

        assertHasProblemContaining(problems, "不允许新增 cmd");
        assertHasProblemContaining(problems, "未分配");
    }

    // ------------------------------------------------------------------ 夹具

    private Path newProtoRoot() throws IOException {
        return tmp.newFolder("proto").toPath();
    }

    private static ProtoSpec.Field field(String message, String name, int number, String type) {
        return new ProtoSpec.Field(message, name, number, type);
    }

    private static ProtoSpec withFields(Path protoFile, ProtoSpec.Field... fields) {
        ProtoSpec spec = new ProtoSpec(protoFile, protoFile.getParent());
        spec.descriptorFileName = protoFile.getFileName().toString();
        for (ProtoSpec.Field field : fields) {
            spec.fields.add(field);
        }
        return spec;
    }

    private static Path writeBaseline(Path protoRoot, ProtoSpec... published) throws IOException {
        Path baseline = protoRoot.resolve("baseline").resolve("field-numbers.txt");
        Files.createDirectories(baseline.getParent());
        Files.writeString(baseline, ProtoValidator.renderBaseline(List.of(published), protoRoot),
                StandardCharsets.UTF_8);
        return baseline;
    }

    private Path writeReadme(String content) throws IOException {
        Path readme = tmp.newFolder("readme-" + System.nanoTime()).toPath().resolve("README.md");
        Files.writeString(readme, content, StandardCharsets.UTF_8);
        return readme;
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
