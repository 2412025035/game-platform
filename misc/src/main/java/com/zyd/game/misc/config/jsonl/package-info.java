/**
 * <b>配置产物的读取</b>（JSONL）：把导表工具生成的 {@code <表名>.jsonl} 读成强类型对象。
 *
 * <h2>校验与读取在同一趟，规则由消费方给</h2>
 * 服务器的校验原则是「<b>读取时校验业务需要的东西</b>」（docs/config-strategy.md §8.2、§14.4）：
 * 一行读进来就转成对象，转不动就是这一行的问题（带行号）；{@code fromJson} 读什么字段，
 * 就是在校验什么 —— 它不读的键（多出来的键、顺序、列数）不检查。
 *
 * <p><b>为什么不按描述符做通用检查</b>：那类检查（类型 / 必填 / 枚举 / 未声明的键）是
 * <b>写侧</b>的职责 —— 那里能定位到具体单元格，策划当场能改。读侧重复一遍的代价是
 * 「产物被手改过」这种配置管理问题变成服务起不来，而真正该拦的业务问题
 * （孤儿行、{@code useType=None} 却填了参数、变长集合为空）通用检查一条也拦不住。
 *
 * <h2>产物被改过怎么发现</h2>
 * 用写侧产出的 {@code manifest.jsonl} 里的 sha256 比对
 * （{@link com.zyd.game.misc.config.jsonl.JsonlManifest}），而不是在启动期把每条记录重验一遍。
 * 前者是一次哈希，后者是每次启动都跑一遍全量校验，且报出来的问题与业务无关。
 *
 * <h2>失败语义</h2>
 * 任一业务检查失败 = <b>抛异常</b>（由组合根转成启动失败），一次报全所有坏行。
 * 不允许「跳过坏行继续跑」—— 那会让某个物品悄悄没有上限，而日志里一切正常。
 *
 * <h2>为什么依赖 gson</h2>
 * 产物是 JSON。手写解析看似省一个依赖，但转义与 Unicode 的边角写错一次就是静默的数据损坏。
 * gson 是纯 Java 的 JSON 库，不碰 I/O、不碰网络 —— 不破坏本模块「GM 进程不要求凭据、
 * 不启动引擎」的边界。
 *
 * @see com.zyd.game.misc.config.jsonl.JsonlReader
 * @see com.zyd.game.misc.config.jsonl.JsonlTable
 * @see com.zyd.game.misc.config.jsonl.JsonlManifest
 */
package com.zyd.game.misc.config.jsonl;
