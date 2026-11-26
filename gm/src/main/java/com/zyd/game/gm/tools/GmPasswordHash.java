package com.zyd.game.gm.tools;

import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 生成 {@code gm.security.operators[*].password} 需要的口令摘要。
 *
 * <p><b>为什么要有这个入口</b>：配置只接受带编码前缀的摘要，运维必须有一条
 * 可复制的生成命令。没有它，实际结果一定是有人把明文写进配置、或者去网上找一个
 * 在线 bcrypt 网站粘密码 —— 后者等于把管理口令发给第三方。
 *
 * <p><b>用法</b>：
 * <pre>{@code
 * java -Dloader.main=com.zyd.game.gm.tools.GmPasswordHash -cp gm-1.0.0.jar \
 *      org.springframework.boot.loader.launch.PropertiesLauncher '你的口令'
 * -> {bcrypt}$2a$10$....
 * }</pre>
 * 发布件是 Spring Boot fat jar，业务类在 {@code BOOT-INF/lib} 与 {@code BOOT-INF/classes} 里，
 * 直接用 {@code -cp gm.jar} 找不到本类 —— 必须让 {@code PropertiesLauncher} 把类路径装进来。
 * 这条命令实测可用（见 {@code platform-results/2026-11-25_gm02-security/}），
 * 不要在文档里写成 {@code java -cp gm.jar ...}，那种写法照做会得到 ClassNotFoundException。
 * 输出整串（含 {@code {bcrypt}}）原样填进配置，不要只取 {@code $2a$} 之后的部分。
 *
 * <p><b>不做什么</b>：不读标准输入（避免口令进 shell 历史时还以为自己很安全）、
 * 不写文件、不回显明文。口令进 shell 历史这件事仍然会发生 —— 用
 * {@code GM_PWD='...'} 之类的环境变量传入后立即清理，比直接写在命令行好。
 */
public final class GmPasswordHash {

    /**
     * 生成配置里需要的整串摘要。
     *
     * @param rawPassword 明文口令
     * @return 形如 {@code {bcrypt}$2a$10$...} 的摘要
     */
    public static String hashOf(String rawPassword) {
        PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        return encoder.encode(rawPassword);
    }

    public static void main(String[] args) {
        if (args.length != 1 || args[0].isEmpty()) {
            System.err.println("用法（发布件是 Spring Boot fat jar，类在 BOOT-INF/lib 里，所以要走 PropertiesLauncher）：");
            System.err.println("  java -Dloader.main=" + GmPasswordHash.class.getName()
                    + " -cp gm-1.0.0.jar org.springframework.boot.loader.launch.PropertiesLauncher <明文口令>");
            System.err.println("输出是配置里 gm.security.operators[*].password 需要的整串摘要（含 {bcrypt} 前缀），请原样填入。");
            System.exit(2);
            return;
        }
        System.out.println(hashOf(args[0]));
    }

    private GmPasswordHash() {
    }
}
