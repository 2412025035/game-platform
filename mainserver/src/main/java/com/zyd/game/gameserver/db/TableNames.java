package com.zyd.game.gameserver.db;

/**
 * 表名的唯一校验入口：<b>全小写 + 下划线</b>（{@code [a-z][a-z0-9_]*}）。
 *
 * <h2>为什么必须小写，而不是驼峰</h2>
 * MySQL 的 {@code lower_case_table_names}（下称 lctn）在三种取值下的行为不同：
 * <ul>
 * <li>lctn=1（Windows 默认）：建表名被<b>折叠成小写存进字典</b>，所以「驼峰表名」在 Windows 上
 * 从来不是真实名字，只是被折叠的别名；</li>
 * <li>lctn=0（Linux 默认）：按原样存、按原样比。此时 {@code FROM ZoneUnit} 与
 * {@code FROM zoneunit} 是<b>两张不同的表</b>，写错一个就报 Table doesn't exist；</li>
 * <li>lctn=2（仅 macOS 大小写不敏感文件系统）：按原样存、不敏感比。</li>
 * </ul>
 * 关键推论：<b>库从 Windows 迁到 Linux 时，字典里存的已经是小写</b>（lctn=1 折叠过），
 * 于是任何驼峰查询在 Linux 上都会失败；反过来小写在 0/1/2 三种模式下都能命中。
 * 而且 lctn 在 MySQL 8.0 初始化后<b>不允许再改</b>（5.7 也要 dump/restore 重建），
 * 所以不能靠「Linux 上配成 1」绕过去。
 *
 * <h2>还有第二类陷阱：按名字查元数据</h2>
 * {@code SHOW TABLES LIKE 'Xxx'} 与 {@code information_schema.TABLES.TABLE_NAME = 'Xxx'}
 * 在 lctn=0 下同样是<b>大小写敏感</b>的。驼峰字面量会让「表存在性检查」误判成「表不存在」，
 * 而失败形态是静默跳过（例如合服记录被当成没这张表），比直接报错更难查。
 *
 * <h2>列名不在此列</h2>
 * MySQL 的<b>列名永远大小写不敏感</b>，所以列名保持驼峰（{@code ZoneUnitId}）没有风险，
 * 不需要为跨平台改名。
 *
 * <p><b>并发</b>：纯函数，无状态，可在任意线程调用。
 */
public final class TableNames {

    /** 全小写 + 下划线；首字符必须是字母（MySQL 允许数字开头但要加反引号，这里直接禁掉）。 */
    private static final String LOWER_SNAKE_CASE = "[a-z][a-z0-9_]*";

    private TableNames() {
    }

    /**
     * 校验并返回表名（去首尾空白）。
     *
     * <p>带首尾空白的名字<b>不 trim 后放行</b>，而是直接拒绝：{@code " c_zonecounter"} 在库里
     * 就是另一张表，trim 掉会让「表名对不上」被悄悄掩盖（见 {@code ZoneMergeRegistryTest}
     * 的 {@code paddedTableNameIsReportedAsMissingInsteadOfSilentlyTrimmed}）。
     *
     * @param tableName 待校验的表名
     * @param owner     调用方名字，写进异常消息，便于定位是谁传错了
     * @return 校验通过的表名（与入参相同，未做任何改写）
     * @throws IllegalArgumentException 为 null、全空白、带首尾空白，或不是 {@code [a-z][a-z0-9_]*}
     */
    public static String requireLowerSnakeCase(String tableName, String owner) {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("<" + owner + "> tableName 不能为空：它是目标标识的一部分");
        }
        if (!tableName.equals(tableName.trim())) {
            throw new IllegalArgumentException("<" + owner + "> tableName 带首尾空白：" + quote(tableName)
                    + "（库里的表名没有空白，trim 掉会掩盖「名字对不上」）");
        }
        if (!tableName.matches(LOWER_SNAKE_CASE)) {
            throw new IllegalArgumentException("<" + owner + "> tableName 必须全小写下划线："
                    + quote(tableName) + "（MySQL 在 lower_case_table_names=0 上按原样匹配，"
                    + "驼峰或大写会找不到表；列名不受此限）");
        }
        return tableName;
    }

    private static String quote(String text) {
        return "「" + text + "」";
    }
}
