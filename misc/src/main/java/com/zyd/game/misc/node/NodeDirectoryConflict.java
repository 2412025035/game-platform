package com.zyd.game.misc.node;

/**
 * 节点目录里一处<b>说不通</b>的地方:同一个 nodeId 在两份来源里对不上。
 *
 * <p>目前唯一的判据是地址不一致(见 {@link NodeRegistrySnapshot#crossCheck})。
 * 之所以要把不一致变成一条可列出的结论、而不是只打一行日志:部署时「库里写的地址」与
 * 「进程实际登记的地址」不一致,现象是「能查到节点但连不上」,而这条现象在日志里分散在两侧,
 * 很难归因。
 *
 * @param nodeId   对不上的节点
 * @param field    哪个字段对不上({@code host} / {@code peerPort} / {@code clientPort})
 * @param expected 权威来源(静态配置)的值
 * @param actual   运行期来源(注册表)的值
 */
public record NodeDirectoryConflict(String nodeId, String field, String expected, String actual) {

    @Override
    public String toString() {
        return nodeId + "." + field + "：静态配置=" + expected + "，运行期注册=" + actual;
    }
}
