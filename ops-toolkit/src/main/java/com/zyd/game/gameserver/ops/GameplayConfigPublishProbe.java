package com.zyd.game.gameserver.ops;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.gameserver.module.activity.config.GameplayConfigDb;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.gameplayconfig.GameplayConfigPublishResult;
import com.zyd.game.misc.gameplayconfig.JdbcGameplayConfigPublisher;

/**
 * 发布一个玩法配置族的新版本（<b>运维 / 验证用的小工具</b>，不是服务的一部分）。
 *
 * <p><b>为什么需要它</b>：{@code GameplayConfigPublisher} 此前只有用例在调 ——
 * 「发一版配置」在命令行上没有入口，于是「发布 → 刷新 → 客户端拿新版本」这条链路的
 * 第一环只能靠写代码验证。这个工具补的就是那一环：它<b>不启动引擎</b>，只连库、写一版。
 *
 * <p><b>它不做的事</b>：不刷新任何进程内缓存、不广播。发布之后要么等 30 秒周期，
 * 要么在目标服上敲 {@code reload_config broadcast}（见 {@code docs/reference/user-guide/tasks-gm-admin.md} §4.2）。
 * 这个分工是有意的：发布是「受控角色」的动作，刷新是「游戏服」的动作。
 *
 * <p><b>幂等</b>：内容与当前版本完全相同时不写库、不涨版本号，打印 {@code unchanged}
 * —— 与 {@link JdbcGameplayConfigPublisher} 的语义一致（重试不会把所有客户端拖去白拉一遍）。
 *
 * <p><b>用法</b>（库连接走 {@code -Dcom.zyd.game.gameplayConfig.dbProperties=<文件>}）：
 * <pre>{@code
 * java -Dcom.zyd.game.gameplayConfig.dbProperties=... \
 *      com.zyd.game.gameserver.ops.GameplayConfigPublishProbe \
 *      --family=probe_reward --operator=probe --entries=gold=100,exp=20
 * }</pre>
 *
 * <p><b>退出码</b>：0 = 发布成功（含 {@code unchanged}）；2 = 用法错误；3 = 失败。
 */
public final class GameplayConfigPublishProbe {

    private static final int EXIT_OK = 0;

    private static final int EXIT_USAGE = 2;

    private static final int EXIT_FAIL = 3;

    private GameplayConfigPublishProbe() {
    }

    public static void main(String[] args) {
        String family = null;
        String operator = "probe";
        String entriesText = null;
        String note = "";
        for (String arg : args) {
            if (arg.startsWith("--family=")) {
                family = arg.substring("--family=".length()).trim();
            } else if (arg.startsWith("--operator=")) {
                operator = arg.substring("--operator=".length()).trim();
            } else if (arg.startsWith("--entries=")) {
                entriesText = arg.substring("--entries=".length()).trim();
            } else if (arg.startsWith("--note=")) {
                note = arg.substring("--note=".length()).trim();
            } else if ("--help".equals(arg)) {
                printUsage();
                return;
            } else {
                System.err.println("不认识的参数：" + arg);
                printUsage();
                System.exit(EXIT_USAGE);
                return;
            }
        }
        if (family == null || entriesText == null) {
            System.err.println("缺少 --family 或 --entries");
            printUsage();
            System.exit(EXIT_USAGE);
            return;
        }
        Map<String, String> entries = parseEntries(entriesText);
        if (entries.isEmpty()) {
            System.err.println("--entries 里没有任何 key=value");
            System.exit(EXIT_USAGE);
            return;
        }
        Optional<GameplayConfigDb> db = GameplayConfigDb.loadConfigured();
        if (db.isEmpty()) {
            System.err.println("没有配置玩法配置库：请加 -D" + GameplayConfigDb.CONFIG_PATH_PROPERTY + "=<properties>");
            System.exit(EXIT_USAGE);
            return;
        }
        int exitCode = EXIT_OK;
        try {
            JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(new Jdbc(db.get().dataSource()));
            GameplayConfigPublishResult result = publisher.publish(family, entries, operator, note);
            System.out.println("PUBLISH_OUTCOME " + result.outcome());
            System.out.println("PUBLISH_SUMMARY " + result.summary());
            if (result.published()) {
                System.out.println("PUBLISH_OK version=" + result.version());
            } else {
                System.out.println("PUBLISH_UNCHANGED version=" + result.version());
            }
        } catch (RuntimeException e) {
            System.out.println("PUBLISH_FAIL " + e);
            e.printStackTrace(System.err);
            exitCode = EXIT_FAIL;
        }
        System.exit(exitCode);
    }

    /**
     * 解析 {@code k1=v1,k2=v2}。
     *
     * <p><b>为什么值里不允许逗号</b>：分隔符只有一种才不会有「这个逗号是分隔符还是值」的歧义；
     * 需要逗号的值请走 {@code --note} 或直接改库。这条限制写在这里，而不是让解析器去猜。
     */
    private static Map<String, String> parseEntries(String text) {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        for (String pair : text.split(",")) {
            String trimmed = pair.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int equals = trimmed.indexOf('=');
            if (equals <= 0) {
                throw new IllegalArgumentException("条目「" + trimmed + "」不是 key=value 形式");
            }
            entries.put(trimmed.substring(0, equals).trim(), trimmed.substring(equals + 1).trim());
        }
        return entries;
    }

    private static void printUsage() {
        System.out.println("用法：");
        System.out.println("  java -D" + GameplayConfigDb.CONFIG_PATH_PROPERTY + "=<properties> \\");
        System.out.println("       " + GameplayConfigPublishProbe.class.getName());
        System.out.println("       --family=<族名> --entries=k1=v1,k2=v2 [--operator=<谁>] [--note=<说明>]");
        System.out.println();
        System.out.println("  发布之后不会刷新任何进程内缓存：要么等 30 秒周期，要么在目标服上敲 reload_config broadcast。");
    }
}
