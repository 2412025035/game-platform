package com.zyd.game.jdbc;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * <b>「仓库外的数据库连接配置」加载器</b>：离线 CLI 共用的一份解析口径。
 *
 * <h2>为什么放在数据层而不是各个 CLI 里</h2>
 * 对账 CLI（{@code misc.item.reconcile}）与邮件保留清理 CLI（{@code misc.mail.retention}）
 * 读的是同一种文件、同四个键、同一套「缺什么就指名什么」的报错。各写一份的结果是
 * 两个工具对「空口令」与「未知键」的处理慢慢分叉 —— 而这类分叉的表现是
 * 「一个工具能连、另一个报配置无效」，排查时第一反应会去查库权限。
 *
 * <h2>键名固定为四个，多一个就报</h2>
 * 多写的键（拼错的 {@code uurl}、把口令写进 {@code user}）在<b>启动期</b>报出来，
 * 而不是等连上之后以「认证失败」或「连到了另一个库」的形式出现。
 *
 * <h2>口令红线</h2>
 * 本类只从文件读口令，不接受命令行参数；调用方打印错误时不得回显 {@code password} 的值。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class JdbcProperties {

    /** 已知键（顺序即报错信息里的展示顺序）。 */
    public static final List<String> KNOWN_KEYS = List.of("url", "user", "password", "driver");

    private JdbcProperties() {
    }

    /**
     * 打开配置指向的库。
     *
     * @param file  配置文件（UTF-8；键见 {@link #KNOWN_KEYS}）
     * @param label 报错时指名的对象（例如「GM 库」「邮件库」），让操作者知道是哪份文件坏了
     * @return 不池化的 {@link Jdbc}（离线 CLI 单线程用，不需要连接池）
     * @throws IOException              文件读不了
     * @throws IllegalArgumentException 文件不存在或配置无效（消息里带绝对路径与具体问题）
     * @throws IllegalStateException    驱动类不在 classpath（消息里带类名）
     */
    public static Jdbc open(Path file, String label) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException(label + "配置文件不存在：" + file.toAbsolutePath().normalize());
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        String driver = properties.getProperty("driver", "").trim();
        if (url == null || url.isBlank()) {
            problems.add("缺少必填键「url」");
        }
        if (user == null || user.isBlank()) {
            problems.add("缺少必填键「user」");
        }
        if (password == null) {
            problems.add("缺少必填键「password」（空口令请显式写 password=）");
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(label + "配置无效（" + file.toAbsolutePath().normalize() + "）："
                    + String.join("；", problems));
        }
        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(label + "驱动类不在 classpath：" + driver, e);
            }
        }
        return new Jdbc(new DriverManagerDataSource(url.trim(), user.trim(), password));
    }
}
