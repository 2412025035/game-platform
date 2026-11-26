package com.zyd.game.gm.audit;

import java.util.List;

/**
 * 一页审计记录。
 *
 * <p><b>{@code hasMore} 的语义要说清</b>：它是「可能还有更多」，不是「确定还有更多」。
 * 判定方式是「本页取满 {@code limit} 行」，所以最后一页恰好是整页时它会返回 {@code true}，
 * 翻过去会得到一页空结果。这个偏差是刻意留的：另一种做法是执行 {@code SELECT COUNT(*)}，
 * 而审计表只增不改、没有分区，全表 COUNT 会成为这个接口里最慢的一条 SQL ——
 * 为了省掉一次空翻页去扫全表，不划算。
 *
 * <p>排序约定：按 {@code Id} 倒序（新的在前）。翻页用 {@code offset}，
 * 期间若有新记录写入，下一页可能出现重复行 —— 对「看最近发生了什么」这个用途来说
 * 可以接受；要严格不重不漏必须改用游标（按 {@code Id < lastId}），等有这个需求再做。
 *
 * @param rows    本页记录，最多 {@code limit} 条
 * @param limit   本次使用的每页大小（服务端已夹到上限内）
 * @param offset  本次使用的偏移
 * @param hasMore 是否可能还有下一页（语义见上）
 */
public record AuditPage(List<AuditEntry> rows, int limit, int offset, boolean hasMore) {
}
