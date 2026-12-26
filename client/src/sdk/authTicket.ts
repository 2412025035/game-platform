/**
 * 当前登录票据（内存单例，不落盘、不写日志）。
 *
 * <p>登录网关同步灰度组与客户端指标上报都要用它鉴权；独立成小模块避免
 * {@code session → loginGateway → bootstrap} 与上报器之间形成循环依赖。
 */
let currentTicket: string | null = null;

/** 记录登录票据；空串视为清除。 */
export function setAuthTicket(ticket: string | null): void {
  const trimmed = ticket?.trim() ?? '';
  currentTicket = trimmed === '' ? null : trimmed;
}

/** 读当前登录票据（没有则 null）。 */
export function getAuthTicket(): string | null {
  return currentTicket;
}

/** 清除登录票据（登录失败 / 登出）。 */
export function clearAuthTicket(): void {
  currentTicket = null;
}
