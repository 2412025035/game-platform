import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
import { createHash } from "node:crypto";
import { readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { join, relative, sep } from "node:path";

/**
 * 构建信息：给 Java 侧一条「改了源码但没重新构建」的守卫用例用（GmBundleTest）。
 *
 * <p>dist 是提交进仓库的（部署机不装 node），所以「改了 src/ 忘了 build」会静默发生。
 * 哈希口径必须与 GmBundleTest.sourcesHash 一致：
 * 文件 = package.json、package-lock.json、vite.config.mjs、index.html + src/ 下全部文件；
 * 按 POSIX 相对路径排序；每项拼「路径 + \n + 文件字节 sha256 + \n」；再整体 sha256。
 *
 * <p>与 config-export/frontend/vite.config.mjs 是同一套算法（两个模块各一份，
 * 因为测试代码不跨模块共享；改口径必须两处一起改）。
 */
function sourcesHash(root) {
  const files = ["package.json", "package-lock.json", "vite.config.mjs", "index.html"]
    .map((name) => join(root, name));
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
    name: "gm-build-info",
    configResolved(config) {
      root = config.root;
      outDir = config.build.outDir;
    },
    closeBundle() {
      const info = {
        format: 1,
        sourcesHash: sourcesHash(root),
        note: "由 npm run build 生成；改了 frontend/src 必须重新构建，否则 GmBundleTest 会红",
      };
      writeFileSync(join(outDir, "build-info.json"), JSON.stringify(info, null, 2) + "\n");
    },
  };
}

export default defineConfig({
  plugins: [vue(), buildInfo()],
  // Spring Boot 把 static/ 挂在站点根，所以资源用绝对路径 /assets/...
  base: "/",
  build: {
    // 直接产出到 Boot 的静态资源目录（提交进仓库，mvn install 不需要 node）
    outDir: "../src/main/resources/static",
    emptyOutDir: true,
    assetsDir: "assets",
    sourcemap: false,
    target: "es2020",
  },
});
