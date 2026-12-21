import { fileURLToPath, URL } from 'node:url';

import vue from '@vitejs/plugin-vue';
import { defineConfig } from 'vitest/config';

// 开发期把 /ws 代理到本机游戏服，避免前端自己处理跨域与端口。
// 生产部署时由反向代理（Nginx 等）把同一个路径转到游戏服的 WebSocket 入口。
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      // 协议单一出处：直接读仓库根的 proto/ 原文（由 protobufjs 动态解析）。
      '@proto': fileURLToPath(new URL('../proto', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/ws': {
        target: process.env.GAME_SERVER_WS ?? 'ws://127.0.0.1:9000',
        ws: true,
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
    sourcemap: true,
  },
  test: {
    environment: 'node',
    include: ['test/**/*.test.ts'],
  },
});
