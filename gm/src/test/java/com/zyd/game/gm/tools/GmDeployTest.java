package com.zyd.game.gm.tools;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 部署工具的行为：init 写出的配置必须能被服务端接受，且不能把明文口令写进文件。
 *
 * <p><b>为什么这些断言值得写</b>：{@code init} 的产物是「一份启动配置」，
 * 它出错的方式都很安静 —— 少一个角色（能登录但什么都看不到）、
 * 口令没编码（启动期才拒绝）、CORS 写了结尾斜杠（浏览器永远匹配不上）。
 * 这些在部署现场排查代价很高，在用例里各一条就能钉住。
 */
class GmDeployTest {

    private static final String BCRYPT_HASH = "{bcrypt}$2a$10$abcdefghijklmnopqrstuv";

    @TempDir
    Path home;

    @Test
    void initWritesConfigThatPassesServerValidation() throws Exception {
        Result result = run("init", "--home=" + home, "--password=change-me");

        assertEquals(0, result.code, "init 应当成功，stderr=" + result.err);
        Path conf = home.resolve("conf/application.yml");
        String text = Files.readString(conf, StandardCharsets.UTF_8);

        assertTrue(text.contains("{bcrypt}"), "口令必须落成摘要，实际：\n" + text);
        assertFalse(text.contains("change-me"), "明文口令不能写进文件：\n" + text);
        assertTrue(text.contains("\"ops\""), "默认操作员名是 ops");
        assertTrue(text.contains("GM_VIEWER") && text.contains("GM_OPERATOR"),
                "默认给两个角色（只读 + 写），少了写角色会表现为「按钮 403」");
        assertTrue(text.contains("enabled: false"),
                "没给 --audit-url 时应显式关闭审计（并在 stderr 告警），实际：\n" + text);
        assertTrue(result.err.contains("WARN"), "关闭审计必须有可见告警，实际：" + result.err);
    }

    @Test
    void initEnablesAuditWhenDatabaseUrlIsGiven() throws Exception {
        Result result = run("init", "--home=" + home, "--password=change-me",
                "--audit-url=jdbc:mariadb://127.0.0.1:3306/platform_gm",
                "--audit-user=gm", "--audit-password=db-pass");

        assertEquals(0, result.code, "stderr=" + result.err);
        String text = Files.readString(home.resolve("conf/application.yml"), StandardCharsets.UTF_8);
        assertTrue(text.contains("enabled: true"), "给了 --audit-url 就必须开启审计：\n" + text);
        assertTrue(text.contains("jdbc:mariadb://127.0.0.1:3306/platform_gm"), "库地址要写进配置");
        assertTrue(text.contains("\"db-pass\""), "库口令要写进配置（文件权限由部署方控制）");
    }

    @Test
    void initRefusesToOverwriteWithoutForce() throws Exception {
        assertEquals(0, run("init", "--home=" + home, "--password=first").code);
        Path conf = home.resolve("conf/application.yml");
        String first = Files.readString(conf, StandardCharsets.UTF_8);

        Result refused = run("init", "--home=" + home, "--password=second");
        assertEquals(GmDeploy.EXIT_REFUSED, refused.code, "已存在的配置默认不覆盖");
        assertEquals(first, Files.readString(conf, StandardCharsets.UTF_8), "被拒绝时文件不能被改");

        assertEquals(0, run("init", "--home=" + home, "--password=second", "--force").code,
                "--force 才允许重写");
        assertFalse(Files.readString(conf, StandardCharsets.UTF_8).equals(first), "--force 后内容应变化");
    }

    @Test
    void initRejectsRoleWithFrameworkPrefix() {
        // ROLE_ 前缀会被框架再补一次（ROLE_ROLE_X），鉴权必然不通过 —— 这种配置不该被写出来。
        Result result = run("init", "--home=" + home, "--password=change-me", "--role=ROLE_GM_VIEWER");

        assertEquals(GmDeploy.EXIT_USAGE, result.code);
        assertTrue(result.err.contains("ROLE_"), "错误消息要指出前缀问题，实际：" + result.err);
        assertFalse(Files.exists(home.resolve("conf/application.yml")), "校验失败时不能留下半份配置");
    }

    @Test
    void initRejectsWildcardCorsOrigin() {
        Result result = run("init", "--home=" + home, "--password=change-me", "--cors-origin=*");

        assertEquals(GmDeploy.EXIT_USAGE, result.code);
        assertTrue(result.err.contains("*"), "错误消息要点明不能写 *，实际：" + result.err);
    }

    @Test
    void initNormalizesTrailingSlashInCorsOrigin() throws Exception {
        // 浏览器发出的 Origin 头不带结尾斜杠；配置里带了就永远匹配不上（跨域一直 403）。
        assertEquals(0, run("init", "--home=" + home, "--password=change-me",
                "--cors-origin=https://gm.example.com/").code);

        String text = Files.readString(home.resolve("conf/application.yml"), StandardCharsets.UTF_8);
        assertTrue(text.contains("\"https://gm.example.com\""), "结尾斜杠要被去掉：\n" + text);
        assertFalse(text.contains("https://gm.example.com/\""), "不能保留结尾斜杠：\n" + text);
    }

    @Test
    void initAcceptsPrecomputedHashVerbatim() throws Exception {
        assertEquals(0, run("init", "--home=" + home, "--password-hash=" + BCRYPT_HASH).code);

        String text = Files.readString(home.resolve("conf/application.yml"), StandardCharsets.UTF_8);
        assertTrue(text.contains(BCRYPT_HASH), "已有摘要时应原样写入，不要二次编码：\n" + text);
    }

    @Test
    void initRejectsPlainAndHashTogether() {
        Result result = run("init", "--home=" + home,
                "--password=change-me", "--password-hash=" + BCRYPT_HASH);

        assertEquals(GmDeploy.EXIT_USAGE, result.code);
        assertTrue(result.err.contains("只能给一个"), "要明确指出二选一，实际：" + result.err);
    }

    @Test
    void hashPrintsBcryptDigest() {
        Result result = run("hash", "change-me");

        assertEquals(0, result.code, "stderr=" + result.err);
        assertTrue(result.out.trim().startsWith("{bcrypt}"), "输出必须是 {bcrypt} 摘要，实际：" + result.out);
    }

    @Test
    void checkReportsMissingLayout() {
        Result result = run("check", "--home=" + home);

        assertEquals(1, result.code, "缺 gm.jar 与配置时应返回非零");
        assertTrue(result.out.contains("[FAIL] gm.jar"), "要指出缺 gm.jar，实际：" + result.out);
        assertTrue(result.out.contains("[FAIL] conf/application.yml"), "要指出缺配置，实际：" + result.out);
    }

    @Test
    void checkAcceptsGeneratedConfig() throws Exception {
        // 模拟部署包根：gm.jar 存在（内容无关），配置由 init 生成。
        Files.write(home.resolve("gm.jar"), new byte[] {1, 2, 3});
        assertEquals(0, run("init", "--home=" + home, "--password=change-me").code);

        Result result = run("check", "--home=" + home);

        assertEquals(0, result.code, "生成的配置应当通过检查，实际输出：\n" + result.out);
        assertTrue(result.out.contains("[OK]   操作员 ops"), "要逐项打印检查结果：\n" + result.out);
        // 前后端可以分开部署：本机没有 web/ 只是 WARN。
        assertTrue(result.out.contains("[WARN] web/index.html"), "缺 web/ 不应算失败：\n" + result.out);
    }

    private static Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            code = GmDeploy.run(args, outStream, errStream);
        }
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private record Result(int code, String out, String err) {
        @Override
        public String toString() {
            return "Result[code=" + code + ", out=" + out + ", err=" + err + "]";
        }
    }
}
