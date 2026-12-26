/**
 * 固定引导脚本（构建产物固定名 {@code /h5/boot.js}，不哈希、no-cache）。
 *
 * <h2>启动顺序（方案 A / A2）</h2>
 * <ol>
 *   <li>按指针键分桶检查启动记录：连续 3 次失败的 build 自动回退（{@code h5.boot.shell} 等）；</li>
 *   <li>登记本次启动（{@code h5.boot.*}），同步生效状态给 Service Worker；</li>
 *   <li>取当前外壳 buildId：有指针立即用指针（先启动、不阻塞首屏）；首次访问才读外壳清单拿 buildId；</li>
 *   <li>从 {@code /h5/builds/<shellBuildId>/index.html} 取业务入口，按相对路径注入 CSS / JS；</li>
 *   <li>后台更新检查由业务入口（{@code main.ts}）在挂载后发起，不阻塞首屏。</li>
 * </ol>
 *
 * <p>回退后指针已更新，下一次加载会按回退后的 buildId 取入口与资源（D2）。
 */
import { beginBootSession } from '../src/hotupdate/bootstrap';
import {
  SHELL_POINTER_KEY,
  localStoragePointer,
  peekShellManifest,
} from '../src/hotupdate/loader';
import type { ShellManifest } from '../src/hotupdate/manifest';
import { buildSwState, notifySwState } from '../src/hotupdate/swBridge';

/** 当前可进入的应用（与业务侧保持一致）。 */
const APPS = ['doudizhu'];

interface BootWindow extends Window {
  __H5_ASSET_BASE__?: string;
}

function baseUrlOf(): string {
  return new URL('./', import.meta.url).href;
}

async function registerServiceWorker(baseUrl: string): Promise<void> {
  if (typeof navigator === 'undefined' || !('serviceWorker' in navigator)) {
    return;
  }
  try {
    await navigator.serviceWorker.register(new URL('./sw.js', baseUrl).href, {
      scope: baseUrl,
      type: 'module',
    });
  } catch (error) {
    // SW 不可用不影响常规加载（旧客户端兜底：走归档目录的网络加载）。
    console.warn('Service Worker 注册失败，退回常规加载', error);
  }
}

/**
 * 按生效 buildId 加载业务入口：读归档目录里的 index.html，注入其中的样式与模块脚本。
 * 脚本与样式地址按 build 根转成绝对地址，确保都经过 SW 的 build 桶。
 */
async function loadBuildEntry(baseUrl: string, buildId: string): Promise<void> {
  const indexUrl = new URL(`builds/${encodeURIComponent(buildId)}/index.html`, baseUrl).href;
  const response = await fetch(indexUrl, { cache: 'no-cache' });
  if (!response.ok) {
    throw new Error(`入口加载失败 ${response.status}：${indexUrl}`);
  }
  const html = await response.text();
  const doc = new DOMParser().parseFromString(html, 'text/html');

  for (const link of Array.from(doc.querySelectorAll('link[href]'))) {
    const rel = link.getAttribute('rel') ?? '';
    if (rel !== 'stylesheet' && rel !== 'modulepreload') {
      continue;
    }
    const href = link.getAttribute('href');
    if (href === null || href === '') {
      continue;
    }
    const element = document.createElement('link');
    element.rel = rel;
    element.href = new URL(href, indexUrl).href;
    if (rel === 'modulepreload') {
      element.as = 'script';
    }
    document.head.appendChild(element);
  }

  const scripts = Array.from(doc.querySelectorAll('script[src]'));
  for (const script of scripts) {
    const rawSrc = script.getAttribute('src');
    if (rawSrc === null || rawSrc === '') {
      continue;
    }
    const element = document.createElement('script');
    const type = script.getAttribute('type');
    element.type = type === null || type === '' ? 'module' : type;
    element.src = new URL(rawSrc, indexUrl).href;
    if (element.type === 'module') {
      element.async = false;
    }
    document.body.appendChild(element);
  }
}

function showFatal(error: unknown): void {
  console.error('客户端引导失败', error);
  const root = document.getElementById('app');
  if (root !== null) {
    root.textContent = '资源加载失败，请检查网络后刷新页面。';
  }
}

async function boot(): Promise<void> {
  const baseUrl = baseUrlOf();
  (window as BootWindow).__H5_ASSET_BASE__ = baseUrl;

  const pointer = localStoragePointer();
  beginBootSession(APPS, pointer);
  void registerServiceWorker(baseUrl);

  let shellManifest: ShellManifest | null = null;
  let buildId = pointer.get(SHELL_POINTER_KEY);
  if (buildId === null || buildId === '') {
    // 首次访问（没有指针）：只读外壳清单拿 shellBuildId，不在这里下载业务文件。
    try {
      shellManifest = await peekShellManifest(baseUrl);
      buildId = shellManifest.shellBuildId;
    } catch (error) {
      showFatal(error);
      return;
    }
  }

  // 同步当前生效状态（含外壳清单完整性）给 SW；应用清单由后台更新检查补全。
  notifySwState(buildSwState(pointer, APPS, { shell: shellManifest }));

  try {
    await loadBuildEntry(baseUrl, buildId);
  } catch (error) {
    showFatal(error);
  }
}

void boot();
