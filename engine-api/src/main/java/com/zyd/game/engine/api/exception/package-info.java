/**
 * 协议与会话层的异常类型。我单独成包，是为了让"会抛哪些异常"成为一份可枚举的契约。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.api.exception.IllegalInByteNumException}
 * （读到的字节数与帧头声明不符）、
 * {@link com.zyd.game.engine.api.exception.IllegalRequestTypeException}
 * （消息类型字节不认识）、
 * {@link com.zyd.game.engine.api.exception.IllegalSessionIdException}
 * （会话标识非法）。
 *
 * <p>
 * <b>依赖方向</b>：本包<b>不依赖</b>本模块的任何其它包，是最低层之一。
 * 由 {@code transport} / {@code session} / {@code handler} 抛出并捕获。
 *
 * <p>
 * <b>边界</b>：这三个异常都表示"对端发来的字节不符合约定"，是<b>连接级</b>错误 ——
 * 处理方式是断开该连接，而不是中断服务器。捕获它们的地方必须记下足以定位的上下文
 * （会话标识、期望值、实际值），否则现场只剩一句"解析失败"。
 */
package com.zyd.game.engine.api.exception;