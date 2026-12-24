import { createApp } from 'vue';

import App from './App.vue';
import './style.css';
import { bootstrapUpdates, markHealthy, updateMetrics } from './hotupdate/bootstrap';

// 资源热更在挂载前跑一次；未配置资源根时立即返回，不影响启动。
// 更新失败也不阻塞：旧版本资源仍在本地缓存里可用。
void bootstrapUpdates(['doudizhu'], '').finally(() => {
  createApp(App).mount('#app');
  // 挂载成功才算「这个版本能启动」：清除启动标记，否则下次启动会被误判为崩溃。
  markHealthy();
});

// 排查用：控制台里 h5UpdateMetrics() 看本次运行的计数。
if (typeof window !== 'undefined') {
  (window as unknown as { h5UpdateMetrics?: () => Record<string, number> }).h5UpdateMetrics = updateMetrics;
}
