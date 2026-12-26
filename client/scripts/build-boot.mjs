/**
 * 构建固定引导层（A0）：产出不哈希的 boot.js / sw.js 与固定 index.html。
 *
 * <p>为什么与业务构建分开：业务层（Vue/Pixi）按 buildId 归档、可热更；
 * 引导层必须永远固定文件名（/h5/index.html、/h5/boot.js、/h5/sw.js）且部署为 no-cache，
 * 否则「更新器自己无法更新」。两个入口分别独立构建（inline 单文件），互不产生共享 chunk。
 */
import { copyFileSync, existsSync, mkdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { build } from 'vite';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '..');
const outDir = resolve(root, 'boot-dist');

async function buildEntry(entry, fileName, emptyOutDir) {
  await build({
    configFile: false,
    root,
    logLevel: 'warn',
    build: {
      outDir,
      emptyOutDir,
      minify: false,
      lib: {
        entry: resolve(root, entry),
        formats: ['es'],
        fileName: () => fileName,
      },
      rollupOptions: {
        output: {
          inlineDynamicImports: true,
        },
      },
    },
  });
}

await buildEntry('boot/boot.ts', 'boot.js', true);
await buildEntry('boot/sw.ts', 'sw.js', false);

mkdirSync(outDir, { recursive: true });
const indexSource = resolve(root, 'boot/index.html');
if (!existsSync(indexSource)) {
  throw new Error(`缺少固定引导页：${indexSource}`);
}
copyFileSync(indexSource, resolve(outDir, 'index.html'));
console.log(`引导层已生成：${outDir}（index.html / boot.js / sw.js）`);
