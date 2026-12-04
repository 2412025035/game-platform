import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
import { createHash } from "node:crypto";
import { readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { join, relative, sep } from "node:path";

/**
 * 构建信息：给 Java 侧一条「改了源码但没重新构建」的守卫用例用。
 *
 * <p>为什么要它：dist 是提交进仓库的（策划机器没有 node），于是「改了 src/ 忘了 build」
 * 会静默发生 —— 线上跑的是旧页面，而所有用例都是绿的。
 * 这里把「参与构建的源码」的 sha256 写进 build-info.json；Java 用例重算一遍比对。
 *
 * <p>哈希口径（Java 侧 StudioBundleTest 必须一模一样）：
 * 文件列表 = frontend/package.json、package-lock.json、vite.config.mjs、index.html、src/ 下全部文件；
 * 按 POSIX 相对路径排序；对每个文件拼「路径 + \n + 该文件字节的 sha256 + \n」；再整体 sha256。
 */
function sourcesHash(root) {
  const fixed = ["package.json", "package-lock.json", "vite.config.mjs", "index.html"];
  const files = [];
  for (const name of fixed) {
    files.push(join(root, name));
  }
  const walk = (dir) => {
    for (const entry of readdirSync(dir).sort()) {
      const full = join(dir, entry);
      if (statSync(full).isDirectory()) {
        walk(full);
      } else {
        files.push(full);
      }
    }
  };
  walk(join(root, "src"));

  const entries = files
    .map((file) => ({
      path: relative(root, file).split(sep).join("/"),
      digest: createHash("sha256").update(readFileSync(file)).digest("hex"),
    }))
    .sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));

  const outer = createHash("sha256");
  for (const entry of entries) {
    outer.update(entry.path + "\n" + entry.digest + "\n");
  }
  return outer.digest("hex");
}

function buildInfo() {
  let root;
  let outDir;
  return {
    name: "config-studio-build-info",
    configResolved(config) {
      root = config.root;
      outDir = config.build.outDir;
    },
    closeBundle() {
      const info = {
        format: 1,
        sourcesHash: sourcesHash(root),
        note: "由 npm run build 生成；改了 frontend/src 必须重新构建，否则 StudioBundleTest 会红",
      };
      writeFileSync(join(outDir, "build-info.json"), JSON.stringify(info, null, 2) + "\n");
    },
  };
}

export default defineConfig({
  plugins: [vue(), buildInfo()],
  // 服务端把 dist 挂在 /studio/ 下，所以资源用绝对路径 /studio/assets/...
  base: "/studio/",
  build: {
    // 直接产出到 Java 模块的资源目录（提交进仓库，mvn install 不需要 node）
    outDir: "../src/main/resources/studio",
    emptyOutDir: true,
    assetsDir: "assets",
    sourcemap: false,
    target: "es2020",
    // 只有一个 CSS 产物（cssCodeSplit=false），所以固定名不会互相覆盖。
    cssCodeSplit: false,
    // 固定文件名（不带内容哈希）：产物是提交进仓库的，带哈希的话每次构建都是
    // 「删一个 index-<hash>.js + 加一个新文件」，git 里看不出改了什么，人也读不懂名字。
    // 代价是浏览器缓存：服务端对这些资源发的是 Cache-Control: no-store
    // （ConfigStudioMain.sendResource），否则「改了前端重新构建」会在浏览器里静默不生效。
    rollupOptions: {
      output: {
        entryFileNames: "assets/config-studio.js",
        chunkFileNames: "assets/config-studio-[name].js",
        assetFileNames: (assetInfo) => {
          const name = assetInfo.names?.[0] ?? assetInfo.name ?? "";
          return name.endsWith(".css") ? "assets/config-studio.css" : "assets/[name]-[hash][extname]";
        },
      },
    },
  },
});
