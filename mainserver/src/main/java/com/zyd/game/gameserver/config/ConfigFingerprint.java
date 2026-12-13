package com.zyd.game.gameserver.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.config.PackageStateConfig;
import com.zyd.game.misc.config.TagsConfig;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;

/**
 * <b>配置内容指纹</b>：把「本进程当前加载到的三份配置」压成一行可比较的字符串。
 *
 * <p><b>它解决什么问题</b>：跨进程广播要回答「对端需要重读吗」。两张只读的既有配置表
 * （{@code CommonConfig} / {@code PackageStateConfig}）<b>没有版本列</b>，玩法配置虽有版本
 * 但只覆盖它自己 —— 于是「版本」只能由<b>内容</b>定义：两边加载到的内容一样，就是同一个版本。
 *
 * <p><b>为什么比较内容而不是比较「谁更新」</b>：发起方刚重读过，它的快照就是库里的当前内容；
 * 接收方的快照若与它<b>逐字节相同</b>，则接收方<b>不需要</b>再读一次库 —— 结论是确定的，
 * 不需要时间戳、不需要「谁先谁后」。反过来，两边内容不同就一定得重读（无论谁更新）。
 *
 * <p><b>为什么不用 {@code toString()} 拼快照</b>：{@code Map} 的迭代顺序与
 * {@code PackageStateConfig} 里 {@code Set} 的顺序在不同进程/不同 JVM 版本下不保证一致，
 * 直接用 {@code toString()} 会得到「内容一样、指纹不同」—— 表现是<b>每次广播都重读</b>
 * （看起来「比对没生效」，却没有任何报错）。所以这里逐项排序后再拼，分隔符用
 * {@code \u0000}（配置值里不会出现）与 {@code \n}（分行）。
 *
 * <p><b>玩法配置未启用时写 {@code disabled}</b>，与 {@code reloadStatus()} 同口径：
 * 「没启用」和「启用但是空的」是两件事，前者不该与后者的指纹相同 ——
 * 否则一台配了库、一台没配的部署会互相认为「一样」。
 *
 * <p><b>定位</b>：公共的指纹拼装器（纯函数、无副作用、可跨线程调用）。它只依赖 {@code misc} 的快照类型，
 * 不认识任何模块：{@code config} 用 {@link #ofConfig} 拼真配置两段，活动模块用 {@link #ofGameplay}
 * 拼玩法一段，{@code PeerExtension} 把两段拼成完整指纹 ——
 * 这样「配置指纹」的定义只有一处，而各模块之间不必互相认识。
 */
public final class ConfigFingerprint {

    /** 配置缓存还没初始化时的指纹：它不等于任何真实指纹（未初始化谈不上「内容相同」）。 */
    public static final String NOT_INITIALIZED = "notInitialized";

    /** 玩法配置未启用时的段值。 */
    public static final String GAMEPLAY_DISABLED = "disabled";

    /** 每段取 SHA-256 的前多少个十六进制字符：64 bit 足够区分「发布了几次」这个量级的差异。 */
    static final int HEX_LENGTH = 16;

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private ConfigFingerprint() {
    }

    /**
     * 计算指纹（三段拼成一行，保持既有格式）。
     *
     * <p><b>为什么还留着这个三参数版本</b>：它描述「本进程当前加载到的三份配置」的完整指纹，
     * 格式（{@code common=… packageState=… gameplay=…}）是跨进程广播比较用的线上口径。
     * 拆分模块之后，两段来自 {@code config}、一段来自 {@code module.activity}，
     * 两段缓存分别通过 {@link #ofConfig} 与 {@link #ofGameplay} 生成，再由 {@code PeerExtension}
     * 拼成同样的字符串 —— 所以这里保留它，让「完整指纹」仍然只有一个定义处。
     *
     * @param common       公共配置快照（键 → 值）
     * @param packageState 包状态配置快照（键 → 行）
     * @param gameplay     玩法配置版本（族 → 版本）；{@code null} = 未启用
     * @return 形如 {@code common=… packageState=… gameplay=…} 的一行
     */
    public static String of(Map<String, String> common,
                            Map<String, PackageStateConfig> packageState,
                            Map<String, GameplayConfigVersion> gameplay) {
        return ofConfig(common, packageState) + " " + ofGameplay(gameplay);
    }

    /**
     * 只拼「真·游戏服配置」两段（{@code common} 与 {@code packageState}）。
     *
     * <p><b>为什么拆出来</b>：这两张表由 {@code config} 持有，而玩法配置由活动模块持有。
     * 组合根把两段拼起来就是完整指纹，各模块不必为了「凑一行」去认识对方的类型。
     *
     * @param common       公共配置快照
     * @param packageState 包状态配置快照
     * @return 形如 {@code common=… packageState=…}
     */
    public static String ofConfig(Map<String, String> common,
                                  Map<String, PackageStateConfig> packageState) {
        return "common=" + hex(canonicalCommon(common))
                + " packageState=" + hex(canonicalPackageState(packageState));
    }

    /**
     * 只拼玩法配置一段（{@code gameplay}）。
     *
     * @param gameplay 玩法配置版本（族 → 版本）；{@code null} = 未启用（写 {@code disabled}，
     *                 与「启用但是空的」区分开）
     * @return 形如 {@code gameplay=…}
     */
    public static String ofGameplay(Map<String, GameplayConfigVersion> gameplay) {
        return "gameplay=" + (gameplay == null ? GAMEPLAY_DISABLED : hex(canonicalGameplay(gameplay)));
    }

    /** 公共配置：键排序后拼 {@code 键 \u0000 值}。 */
    static String canonicalCommon(Map<String, String> common) {
        if (common == null || common.isEmpty()) {
            return "";
        }
        List<String> keys = new ArrayList<String>(common.keySet());
        Collections.sort(keys);
        StringBuilder text = new StringBuilder(keys.size() * 48);
        for (String key : keys) {
            text.append(key).append('\u0000').append(common.get(key)).append('\n');
        }
        return text.toString();
    }

    /**
     * 包状态配置：按 {@code key()} 排序后拼行字段。
     *
     * <p>逐字段拼而不是用 {@code toString()}：那个方法里含 {@code TagsConfig} 的 {@code Set}
     * 迭代顺序，跨进程不保证一致。
     */
    static String canonicalPackageState(Map<String, PackageStateConfig> packageState) {
        if (packageState == null || packageState.isEmpty()) {
            return "";
        }
        List<String> keys = new ArrayList<String>(packageState.keySet());
        Collections.sort(keys);
        StringBuilder text = new StringBuilder(keys.size() * 96);
        for (String key : keys) {
            PackageStateConfig row = packageState.get(key);
            text.append(key).append('\u0000')
                    .append(row.getEnvId()).append('\u0000')
                    .append(row.getPackageId()).append('\u0000')
                    .append(row.getVersion()).append('\u0000')
                    .append(row.isUsing()).append('\u0000')
                    .append(canonicalTags(row.getZoneTagsConfig())).append('\u0000')
                    .append(canonicalTags(row.getNoticeTagsConfig())).append('\n');
        }
        return text.toString();
    }

    /** 玩法配置：族名排序后拼 {@code 族 \u0000 版本}（内容由版本唯一确定，不必再拼内容）。 */
    static String canonicalGameplay(Map<String, GameplayConfigVersion> gameplay) {
        if (gameplay == null || gameplay.isEmpty()) {
            return "";
        }
        List<String> families = new ArrayList<String>(gameplay.keySet());
        Collections.sort(families);
        StringBuilder text = new StringBuilder(families.size() * 40);
        for (String family : families) {
            text.append(family).append('\u0000').append(gameplay.get(family).version()).append('\n');
        }
        return text.toString();
    }

    private static String canonicalTags(TagsConfig tags) {
        if (tags == null) {
            return "";
        }
        return sorted(tags.getAllowedTags()) + '|' + sorted(tags.getHiddenTags()) + '|' + sorted(tags.getDenyTags());
    }

    private static String sorted(java.util.Set<String> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        List<String> list = new ArrayList<String>(values);
        Collections.sort(list);
        return String.join(",", list);
    }

    /** 文本的 SHA-256 前 {@value #HEX_LENGTH} 个十六进制字符。 */
    static String hex(String text) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // 每个 Java 平台实现都必须提供 SHA-256；真缺了就不能静默退化成「总是不同」的指纹。
            throw new IllegalStateException("运行时不提供 SHA-256，无法计算配置指纹", e);
        }
        byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(HEX_LENGTH);
        for (int i = 0; i < HEX_LENGTH; i++) {
            int value = hash[i / 2] & 0xFF;
            hex.append(HEX[(i % 2 == 0 ? value >>> 4 : value) & 0x0F]);
        }
        return hex.toString();
    }
}
