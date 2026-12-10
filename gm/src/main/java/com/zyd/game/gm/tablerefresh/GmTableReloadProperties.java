package com.zyd.game.gm.tablerefresh;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 「读表刷库」的配置（{@code gm.table-reload.*}）。
 *
 * <h2>为什么必须显式给白名单</h2>
 * 这个功能的能力是「用一份文件替换一张物理表」。不限制表名的话，GM 就等价于一个
 * <b>任意表写入器</b> —— 一次误操作可以把玩家库的某张表刷空。所以
 * {@link #tables} 为空时<b>一个表都不许刷</b>，默认拒绝比默认放行安全。
 *
 * <h2>为什么要单独一个目标库连接</h2>
 * 被刷的表（活动运行参数）不在 {@code platform_config} 里，而在业务库。
 * 所以这里给一份独立连接；记录表 {@code table_reload_log} 仍写在平台自己的库里
 * （与运营参数发布记录同库，便于对账）。
 *
 * @param enabled 是否启用；默认 {@code false}（关着时接口不存在，404）
 * @param jdbc    目标库连接（启用时 {@code url} 必填）
 * @param tables  允许被刷新的物理表名；空 = 一个都不许刷
 * @param maxBytes 单次上传的总字节上限；默认 {@value #DEFAULT_MAX_BYTES}
 */
@ConfigurationProperties("gm.table-reload")
public record GmTableReloadProperties(
        boolean enabled,
        Jdbc jdbc,
        List<String> tables,
        Long maxBytes) {

    /** 默认上限 32 MB：一张活动参数表是几千行的量级，超过这个量的东西不该走这条路。 */
    public static final long DEFAULT_MAX_BYTES = 32L * 1024 * 1024;

    /**
     * 目标库连接参数。
     *
     * @param url      JDBC URL（启用时必填）
     * @param username 用户名
     * @param password 口令（部署方用环境变量注入，<b>不进仓库</b>）
     * @param driver   驱动类名；为空按 URL 自动发现
     */
    public record Jdbc(String url, String username, String password, String driver) {
    }

    public GmTableReloadProperties {
        // 环境变量写成 GM_TABLE_RELOAD_TABLES 时，空值会被绑定成 [""]，不过滤的话
        // 「一个空表名」会进白名单，看起来配了、其实什么都没配。
        List<String> allowed = new ArrayList<String>();
        if (tables != null) {
            for (String table : tables) {
                if (table != null && !table.isBlank()) {
                    allowed.add(table.trim());
                }
            }
        }
        tables = List.copyOf(allowed);
        maxBytes = (maxBytes == null || maxBytes <= 0) ? DEFAULT_MAX_BYTES : maxBytes;
    }

    /**
     * 这张表是否允许被刷。
     *
     * @param table 物理表名（= 上传文件名去掉扩展名）
     * @return 白名单里有它才算允许
     */
    public boolean allowed(String table) {
        return table != null && tables.contains(table);
    }
}
