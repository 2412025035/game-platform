import { createApp } from 'vue';

import App from './App.vue';
import './style.css';
import { bootstrapUpdates, markHealthy, updateMetrics } from './hotupdate/bootstrap';
import { reportClientMetrics } from './hotupdate/metricsReporter';

// 先挂载业务、再后台检查更新：清单慢/超时都不该阻塞首屏（A2 / D4）。
createApp(App).mount('#app');
// 挂载成功才算「这个版本能启动」：清除启动标记（boot.js 已按指针键分桶登记，未清除时连续 3 次失败回退）。
markHealthy();
// 健康启动成功后上报一次（未登录 / 未配网关时只保留本地计数，不制造请求）。
void reportClientMetrics('healthy');

setTimeout(() => {
  void bootstrapUpdates(['doudizhu'], '');
}, 0);

// 排查用：控制台里 h5UpdateMetrics() 看本次运行的计数。
if (typeof window !== 'undefined') {
  (window as unknown as { h5UpdateMetrics?: () => Record<string, number> }).h5UpdateMetrics = updateMetrics;
}
