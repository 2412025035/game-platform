package com.zyd.game.gm.configtable;

import java.util.List;

/**
 * <b>一份已入库的内容表快照</b>（GM 上传接口的应答）。
 *
 * <p><b>为什么要回 {@code applyCommand}</b>：GM 与游戏服之间没有管理通道客户端
 * （GM 只有互调查询/发放的 gRPC 客户端），所以「让线上生效」这一步由操作员在目标服上执行。
 * 应答直接给出可粘贴的命令，省掉「还要去翻文档才知道命令长什么样」。
 *
 * @param dir          服务器上的绝对路径（快照目录）
 * @param snapshotId   清单内容哈希的前 12 位（页面展示用，与游戏服日志里的 {@code snapshot=} 对得上）
 * @param fullSnapshotId 完整 64 位哈希（切换生效/通知时必须用完整值）
 * @param bytes        整份快照的字节数
 * @param tables       每张表的产物文件与字节数
 * @param applyCommand 在目标游戏服上执行的命令（未接库的部署）；接库时为页面操作提示
 */
public record GmConfigTableView(String dir, String snapshotId, String fullSnapshotId, long bytes,
                                List<TableEntry> tables, String applyCommand) {

    /**
     * 一张表的产物。
     *
     * @param table 逻辑表名（与游戏服清单一致）
     * @param file  文件名
     * @param bytes 字节数
     */
    public record TableEntry(String table, String file, long bytes) {
    }
}
