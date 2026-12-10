package com.zyd.game.gameserver.module.item.stuff;

/**
 * <b>一种材料（{@code stuff.jsonl} 的一行）</b>。
 *
 * <h2>为什么只有这四个字段</h2>
 * 只收<b>服务器会用到</b>的：主键（{@link #id()}）、认人用的名字、是否上架（{@link #using()}，
 * 决定能不能被发放）、单格堆叠上限（{@link #stackLimit()}）。
 *
 * <p>产物里还有子类、品质、显示权重、特效等级、资源路径、获取途径、描述 ——
 * 子类目前没有系统按它分支（Excel 的说明只写了「2:粮草」，而数据里 1 与 2 都有，
 * 枚举边界不明），其余是客户端展示。**等某个系统真的要按它分支时再加**，
 * 加的时候同时补上它的校验 —— 读侧的原则是「读什么就校验什么」。
 *
 * <p><b>并发</b>：不可变，可跨线程传递。
 *
 * @param id         材料 id（主键，{@code 编号}）
 * @param name       名字（{@code 名字}）；GM 与日志靠它认人，所以不允许空
 * @param using      是否上架（{@code 上下架}）；产物里是 0 / 1
 * @param stackLimit 单格堆叠上限（{@code 堆叠上限}）；0 表示无上限
 */
public record StuffConfig(long id, String name, boolean using, int stackLimit) {

    /** 从 Luban 生成的材料行构造领域对象。 */
    public static StuffConfig from(com.zyd.game.config.gen.item.Stuff row) {
        return new StuffConfig(row.id, row.name, row.isUsing != 0, row.stackLimit);
    }
}
