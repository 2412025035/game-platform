package com.zyd.game.gm.user;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code gm_item_command.ItemsText} 的编解码：<b>规范化意图文本</b>。
 *
 * <p>格式：{@code type:defineId:amount;type:defineId:amount;...}，行按「种类 + 定义 id」
 * 升序、同键行已合并（合并发生在 {@link GmItemCommand} 的校验里）。
 *
 * <h2>为什么不用 JSON</h2>
 * 这一列只服务一件事：重启后把「要发什么」原样重建出来。它不需要可扩展结构，
 * 而引入序列化库换来的是一组新的失效方式（版本升级、字段改名、未知属性策略）。
 * 种类名受 {@code [a-z][a-z0-9_]*} 约束，所以 {@code :} 与 {@code ;} 是安全分隔符。
 *
 * <p><b>为什么不用 {@code Integer.parseInt} 兜底</b>：库里的值只由本类写入，
 * 解不出来说明有人手工改过行 —— 那时要报错并指出是哪一段，而不是当成 0 继续发放。
 *
 * <p><b>并发</b>：无状态。
 */
final class GmItemCommandText {

    private GmItemCommandText() {
    }

    /** 编码；行必须已规范化（{@link GmItemCommand} 的构造期已保证）。 */
    static String encode(List<GmItemCommand.Row> rows) {
        StringBuilder text = new StringBuilder(rows.size() * 24);
        for (GmItemCommand.Row row : rows) {
            if (text.length() > 0) {
                text.append(';');
            }
            text.append(row.type()).append(':').append(row.defineId()).append(':').append(row.amount());
        }
        return text.toString();
    }

    /**
     * 解码。
     *
     * @throws IllegalStateException 文本被手工改坏（缺段、非数字）
     */
    static List<GmItemCommand.Row> decode(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("意图文本为空：这条命令没有可重放的载荷（谁改过这张表？）");
        }
        List<GmItemCommand.Row> rows = new ArrayList<>();
        for (String part : text.split(";", -1)) {
            String[] fields = part.split(":", -1);
            if (fields.length != 3) {
                throw new IllegalStateException("意图文本的段落不是 type:defineId:amount 三段：「" + part
                        + "」（整段：" + text + "）");
            }
            try {
                rows.add(new GmItemCommand.Row(fields[0], Integer.parseInt(fields[1]),
                        Long.parseLong(fields[2])));
            } catch (NumberFormatException e) {
                throw new IllegalStateException("意图文本里的数字解不出来：「" + part + "」（整段：" + text + "）", e);
            }
        }
        return rows;
    }
}
