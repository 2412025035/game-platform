/**
 * 资源库口令的加解密（{@code PwdCrypt}）：DES/ECB/PKCS5Padding + 大写十六进制。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的第 1 片产物。
 * 资源库 {@code PhysicalDbSource.AccountLevel1..3} 里存的是<b>加密后</b>的口令，
 * 连库前必须用这里解出明文。施工计划见 {@code archive/plans/done/dbconnector-exit-plan.md}。
 *
 * <p><b>依赖方向</b>（实测）：不依赖本模块任何包，只用 JDK 的 JCE。
 * 这是有意的 —— 这一层要在「基础设施第 1 段」被用到，那时日志链与配置链都还没起来。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li>算法细节必须与资源库里的历史数据<b>逐字节一致</b>（向量钉在 {@code PwdCryptTest}）；
 *       改算法等于让所有库口令解不开，而报错看起来像「账号密码错」；</li>
 *   <li>只处理「十六进制密文 ↔ 明文字符串」：不读配置、不建连接、<b>不打印口令</b>；</li>
 *   <li>明文含非 ASCII 字符时字符集才有影响（本类固定 UTF-8）；现有口令都是 ASCII。</li>
 * </ul>
 */
package com.zyd.game.gameserver.db.crypto;
