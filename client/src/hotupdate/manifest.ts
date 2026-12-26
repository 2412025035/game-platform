/**
 * 资源清单的类型与校验（纯函数，无 IO）。
 *
 * <h2>为什么清单要校验而不是直接断言</h2>
 * 清单是唯一可变指针：它来自网络、又决定「加载哪份资源」。
 * 一份字段缺失的清单如果被当成合法数据，表现会是「白屏」或「新旧资源混用」，
 * 而不是一条可读的错误。所以解析失败一律抛 {@link ManifestError}，由加载器放弃本次更新、保留旧版本。
 */

/** 清单格式版本；字段不兼容时递增。 */
export const MANIFEST_SCHEMA = 2;

/** 单个资源条目：路径是相对清单所在 build 根的路径。 */
export interface ManifestFile {
  /** 相对路径，例如 {@code assets/index-abc.js}。 */
  path: string;
  /** B 类资源（纹理/音频等）的逻辑名，例如 {@code table/bg}；A 类可省略。 */
  logical?: string;
  /** 入口文件标记（通常只有 {@code index.html}）；A5 约定可省略，用 logical='entry' 亦可。 */
  entry?: boolean;
  /** 字节数（展示进度用，校验以 integrity 为准）。 */
  size?: number;
  /** SRI 形式的哈希，例如 {@code sha256-<base64>}。 */
  integrity: string;
}

/** 外壳清单：常驻、很小，只指向外壳自身文件与 appId 列表。 */
export interface ShellManifest {
  schema: number;
  shellBuildId: string;
  apps: string[];
  files: ManifestFile[];
}

/** 应用清单：进入某个游戏时才拉取。 */
export interface AppManifest {
  schema: number;
  appId: string;
  buildId: string;
  group: string;
  /** 外壳的最低 buildId；不满足时提示刷新外壳，不下载该 app。 */
  minShell?: string;
  files: ManifestFile[];
}

/** 清单不合法（字段缺失、类型不对、schema 不兼容）。 */
export class ManifestError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'ManifestError';
  }
}

function asRecord(value: unknown, what: string): Record<string, unknown> {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    throw new ManifestError(`${what} 必须是对象`);
  }
  return value as Record<string, unknown>;
}

function asString(value: unknown, what: string): string {
  if (typeof value !== 'string' || value.trim() === '') {
    throw new ManifestError(`${what} 必须是非空字符串`);
  }
  return value;
}

function asFiles(value: unknown): ManifestFile[] {
  if (!Array.isArray(value) || value.length === 0) {
    throw new ManifestError('files 必须是非空数组');
  }
  return value.map((raw, index) => {
    const item = asRecord(raw, `files[${index}]`);
    const path = asString(item.path, `files[${index}].path`);
    if (path.startsWith('/') || path.includes('..')) {
      throw new ManifestError(`files[${index}].path 必须是相对路径且不能包含 ..：${path}`);
    }
    const integrity = asString(item.integrity, `files[${index}].integrity`);
    if (!/^sha256-[A-Za-z0-9+/=]+$/.test(integrity)) {
      throw new ManifestError(`files[${index}].integrity 必须是 sha256-<base64>`);
    }
    const file: ManifestFile = { path, integrity };
    if (item.logical !== undefined) {
      file.logical = asString(item.logical, `files[${index}].logical`);
    }
    if (item.entry !== undefined) {
      if (typeof item.entry !== 'boolean') {
        throw new ManifestError(`files[${index}].entry 必须是布尔值`);
      }
      file.entry = item.entry;
    }
    if (item.size !== undefined) {
      if (typeof item.size !== 'number' || !Number.isFinite(item.size) || item.size < 0) {
        throw new ManifestError(`files[${index}].size 必须是非负数`);
      }
      file.size = item.size;
    }
    return file;
  });
}

function checkSchema(value: unknown): void {
  if (value !== MANIFEST_SCHEMA) {
    throw new ManifestError(`不支持的清单版本 schema=${String(value)}（期望 ${MANIFEST_SCHEMA}）`);
  }
}

/** 解析外壳清单；任何不合法字段都抛 {@link ManifestError}。 */
export function parseShellManifest(raw: unknown): ShellManifest {
  const root = asRecord(raw, 'shell manifest');
  checkSchema(root.schema);
  const shellBuildId = asString(root.shellBuildId, 'shellBuildId');
  if (!Array.isArray(root.apps) || root.apps.some((app) => typeof app !== 'string' || app.trim() === '')) {
    throw new ManifestError('apps 必须是 appId 字符串数组');
  }
  const apps = (root.apps as string[]).map((app) => app.trim());
  if (new Set(apps).size !== apps.length) {
    throw new ManifestError('apps 不能重复');
  }
  return { schema: MANIFEST_SCHEMA, shellBuildId, apps, files: asFiles(root.files) };
}

/** 解析应用清单。 */
export function parseAppManifest(raw: unknown): AppManifest {
  const root = asRecord(raw, 'app manifest');
  checkSchema(root.schema);
  const appId = asString(root.appId, 'appId');
  const buildId = asString(root.buildId, 'buildId');
  const group = asString(root.group, 'group');
  const manifest: AppManifest = { schema: MANIFEST_SCHEMA, appId, buildId, group, files: asFiles(root.files) };
  if (root.minShell !== undefined) {
    manifest.minShell = asString(root.minShell, 'minShell');
  }
  return manifest;
}

/**
 * 外壳是否满足应用要求的最低版本。
 *
 * <p>buildId 形如 {@code b-shell-2026-12-22-8f3a2c}，含时间戳，按字典序比较即可表达「新旧」；
 * 这里只做相等/包含判断的更保守版本：不满足 {@code minShell} 就提示刷新，宁可多提示也不加载半套资源。
 */
export function shellSatisfies(shellBuildId: string, minShell: string | undefined): boolean {
  if (minShell === undefined || minShell === '') {
    return true;
  }
  return shellBuildId === minShell || shellBuildId.localeCompare(minShell) >= 0;
}
