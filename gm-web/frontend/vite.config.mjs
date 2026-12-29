import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
import { createHash } from "node:crypto";
import { existsSync, readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { join, relative, sep } from "node:path";

/**
 * 构建信息：记录参与构建的源码哈希，写到产物根的 build-info.json，便于核对部署的是哪份源码。
 *
 * <p>产物由 Maven（frontend-maven-plugin）在 generate-resources 阶段调 npm run build 生成到
 * ../target/dist/，不再提交进仓库；改了 frontend/src 后下次 mvn 构建会自动重新生成。
 *
 * <p>哈希口径（与 config-export 的 buildInfo 插件同源）：
 * 文件 = package.json、package-lock.json、vite.config.mjs、index.html + src/ 与 public/ 下全部文件；
 * 按 POSIX 相对路径排序；每项拼「路径 + \n + 文件字节 sha256 + \n」；再整体 sha256。
 *
 * <p>public/config.js 是部署期运行时配置（后端地址），也纳入哈希。
 */
function sourcesHash(root) {
  const files = ["package.json", "package-lock.json", "vite.config.mjs", "index.html"]
    .map((name) => join(root, name))
    .filter((file) => existsSync(file));
  const walk = (dir) => {
    if (!existsSync(dir)) {
      return;
    }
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
  walk(join(root, "public"));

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
        note: "由 npm run build 生成；Maven 构建期自动重建，产物不进仓库",
      };
      writeFileSync(join(outDir, "build-info.json"), JSON.stringify(info, null, 2) + "\n");
    },
  };
}

export default defineConfig({
  plugins: [vue(), buildInfo()],
  // 静态托管在站点根；若部署到子路径，改 base 并重新构建。
  base: "/",
  server: {
    // 本地开发：前端 5173，后端默认 17000。代理让 config.js 留空也能跑，
    // 同时避免开发期就被 CORS 拦住（跨域配置只在「真的跨来源部署」时才需要）。
    proxy: {
      "/api": "http://127.0.0.1:17000",
      "/actuator": "http://127.0.0.1:17000",
    },
  },
  build: {
    // Maven 构建期生成到 gm-web/target/dist（mvn clean 清掉，不进仓库），再由资源复制进 jar 根。
    outDir: "../target/dist",
    emptyOutDir: true,
    assetsDir: "assets",
    sourcemap: false,
    target: "es2020",
  },
});
