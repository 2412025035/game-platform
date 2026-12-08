import { computed, ref } from "vue";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import enLocale from "element-plus/es/locale/lang/en";

/**
 * config-studio 的多语言（zh / en）。
 *
 * <p>定位：本文件是界面文案的唯一来源。页面里直接写中文串会让「支持多语言」
 * 在下一次改动时退化成单语言，所以新增文案必须两边同时补 key。
 *
 * <p>默认中文，选择存 localStorage；读取失败（隐私模式 / 禁用存储）退回中文，
 * 不让工具因为存不了偏好而打不开。
 *
 * <p>Element Plus 自身文案由 App.vue 的 el-config-provider 用同一个 locale 下发。
 */

const STORAGE_KEY = "config-studio.locale";

function readStored() {
  try {
    return localStorage.getItem(STORAGE_KEY) === "en" ? "en" : "zh";
  } catch (e) {
    return "zh";
  }
}

export const locale = ref(readStored());

export const elementLocale = computed(() => (locale.value === "en" ? enLocale : zhCn));

export const localeOptions = [
  { value: "zh", label: "中文" },
  { value: "en", label: "English" },
];

export function setLocale(value) {
  locale.value = value === "en" ? "en" : "zh";
  try {
    localStorage.setItem(STORAGE_KEY, locale.value);
  } catch (e) {
    // 存不进去只影响下次打开。
  }
  if (typeof document !== "undefined") {
    document.documentElement.lang = locale.value === "en" ? "en" : "zh-CN";
  }
}

const zhMessages = {
  "app.brand": "config-studio",
  "app.subtitle": "导表校验与导出",
  "app.language": "语言",

  "status.notStarted": "未开始",
  "status.chooseDir": "先选目录",
  "status.scanning": "扫描中…",
  "status.workbooks": "{n} 个工作簿",
  "status.noDescriptors": "这个目录不是 Luban 工程",
  "status.chooseRoot": "先选一个 Luban 工程目录",
  "status.removed": "已移除，选一个目录继续",
  "status.checking": "校验中…",
  "status.checkPassed": "校验通过",
  "status.errorCount": "{n} 条错误",
  "status.exporting": "导出中…",
  "status.exportDone": "导出完成",
  "status.publishing": "发布中…",
  "status.published": "已发布：{id}",

  "source.title": "数据源",
  "source.descriptorDir": "Luban 工程目录",
  "source.selectPlaceholder": "选一个记住的目录",
  "source.choose": "选择…",
  "source.remove": "移除",
  "source.rememberHint": "记住最近用过的目录（存在用户目录，不用每次重选）；放 luban.conf 的目录，例如 platform/export/luban",
  "source.outDir": "产物目录（自动推导）",
  "source.outPlaceholder": "随工程目录自动推导",
  "source.outHint": "规则：与 export 同级的 common_conf/server（platform/common_conf/server）",
  "source.rescan": "重新扫描",
  "source.check": "校验",
  "source.export": "导出",
  "source.publish": "发布到开发环境",

  "wb.title": "工作簿",
  "wb.selected": "{selected} / {total} 已选",
  "wb.empty": "还没有扫描",
  "wb.selectAll": "全选",
  "wb.tableCount": "{n} 张表",
  "wb.products": "产物：{list}",
  "wb.listSeparator": "、",

  "empty.title": "先选一个 Luban 工程目录",
  "empty.body": "一个数据表一个导出单元；勾选多个可以一次校验、一次导出（Luban 实际按整工程导出）。产物按规则写进与 export 同级的 common_conf/server。",
  "empty.choose": "选择工程目录…",

  "check.errors": "错误",
  "check.warnings": "警告",
  "check.workbooks": "工作簿",
  "check.col.location": "位置",
  "check.col.value": "值",
  "check.col.message": "说明",
  "check.noProblems": "没有发现问题。",
  "check.skipped": "跳过（没有声明）：{list}",
  "check.wholeTable": "整表",
  "check.sheet": "Sheet「{sheet}」",
  "check.row": "第 {n} 行",
  "check.column": "列「{col}」",
  "check.copyRow": "第{n}行",
  "check.copied": "已复制：{text}",
  "check.copyFailed": "复制失败，请手动记下：{text}",
  "wb.badgeErrors": "{n} 条错误",
  "wb.badgeWarnings": "通过（有警告）",
  "wb.badgePassed": "通过",

  "publish.tablesPublished": "张表已发布",
  "publish.title": "已发布到开发环境",
  "publish.col.table": "产物",
  "publish.col.file": "文件",
  "publish.col.bytes": "字节数",
  "publish.hint": "快照 {id}：与游戏服启动日志里的 snapshot= 前缀对得上。",
  "publish.message": "已发布到 {dir}",

  "export.changed": "张表有变化",
  "export.exported": "张表已导出",
  "export.diffTitle": "差异摘要",
  "export.col.table": "产物",
  "export.col.rows": "行数",
  "export.col.addRemove": "增 / 删",
  "export.col.content": "内容",
  "export.changedYes": "已变",
  "export.changedNo": "未变",
  "export.diffHint": "清单（manifest.jsonl）会列出目录里所有存在的产物：本次没重导、但仍在目录里的也会保留条目。",
  "export.manifestTitle": "清单条目",
  "export.col.file": "文件",
  "export.col.rows": "行数",
  "export.col.sha": "sha256",

  "picker.title": "选择 Luban 工程目录",
  "picker.up": "上级",
  "picker.hasDescriptors": "这个目录下有 {n} 个 *.table.xml，可以直接用",
  "picker.hint": "点目录进入；带数字的表示该目录里有几个 *.table.xml。",
  "picker.descriptorCount": "{n} 个描述符",
  "picker.noSubdirs": "没有子目录",
  "picker.cancel": "取消",
  "picker.use": "用这个目录",

  "error.notJson": "服务端返回的不是 JSON：{text}",
  "error.selectWorkbook": "先勾选至少一个工作簿",
};

const enMessages = {
  "app.brand": "config-studio",
  "app.subtitle": "Table validation & export",
  "app.language": "Language",

  "status.notStarted": "Not started",
  "status.chooseDir": "Select a directory first",
  "status.scanning": "Scanning…",
  "status.workbooks": "{n} workbooks",
  "status.noDescriptors": "This directory is not a Luban project",
  "status.chooseRoot": "Select a Luban project directory first",
  "status.removed": "Removed, select a directory to continue",
  "status.checking": "Validating…",
  "status.checkPassed": "Validation passed",
  "status.errorCount": "{n} errors",
  "status.exporting": "Exporting…",
  "status.exportDone": "Export complete",
  "status.publishing": "Publishing…",
  "status.published": "Published: {id}",

  "source.title": "Data Source",
  "source.descriptorDir": "Luban Project Directory",
  "source.selectPlaceholder": "Select a remembered directory",
  "source.choose": "Choose…",
  "source.remove": "Remove",
  "source.rememberHint": "Remembers recently used directories (stored in your user directory, no need to re-select each time); the directory containing luban.conf, e.g. platform/export/luban",
  "source.outDir": "Output Directory (derived)",
  "source.outPlaceholder": "Derived from the project directory",
  "source.outHint": "Rule: common_conf/server next to export (platform/common_conf/server)",
  "source.rescan": "Rescan",
  "source.check": "Validate",
  "source.export": "Export",
  "source.publish": "Publish to Dev",

  "wb.title": "Workbooks",
  "wb.selected": "{selected} / {total} selected",
  "wb.empty": "Not scanned yet",
  "wb.selectAll": "Select all",
  "wb.tableCount": "{n} tables",
  "wb.products": "Products: {list}",
  "wb.listSeparator": ", ",

  "empty.title": "Select a Luban project directory first",
  "empty.body": "One data table is one export unit; select multiple to validate and export in one go (Luban actually exports the whole project). Products are written to common_conf/server next to export, following the rule.",
  "empty.choose": "Choose project directory…",

  "check.errors": "Errors",
  "check.warnings": "Warnings",
  "check.workbooks": "Workbooks",
  "check.col.location": "Location",
  "check.col.value": "Value",
  "check.col.message": "Message",
  "check.noProblems": "No problems found.",
  "check.skipped": "Skipped (not declared): {list}",
  "check.wholeTable": "Whole sheet",
  "check.sheet": "Sheet \"{sheet}\"",
  "check.row": "Row {n}",
  "check.column": "Column \"{col}\"",
  "check.copyRow": "row {n}",
  "check.copied": "Copied: {text}",
  "check.copyFailed": "Copy failed, please note it down: {text}",
  "wb.badgeErrors": "{n} errors",
  "wb.badgeWarnings": "Passed (with warnings)",
  "wb.badgePassed": "Passed",

  "publish.tablesPublished": "tables published",
  "publish.title": "Published to Dev",
  "publish.col.table": "Product",
  "publish.col.file": "File",
  "publish.col.bytes": "Bytes",
  "publish.hint": "Snapshot {id}: matches the snapshot= prefix in the game server startup log.",
  "publish.message": "Published to {dir}",

  "export.changed": "tables changed",
  "export.exported": "tables exported",
  "export.diffTitle": "Diff Summary",
  "export.col.table": "Product",
  "export.col.rows": "Rows",
  "export.col.addRemove": "Added / Removed",
  "export.col.content": "Content",
  "export.changedYes": "Changed",
  "export.changedNo": "Unchanged",
  "export.diffHint": "The manifest (manifest.jsonl) lists every product present in the directory: entries for products not re-exported this time but still present are kept.",
  "export.manifestTitle": "Manifest Entries",
  "export.col.file": "File",
  "export.col.rows": "Rows",
  "export.col.sha": "sha256",

  "picker.title": "Choose Luban Project Directory",
  "picker.up": "Up",
  "picker.hasDescriptors": "This directory contains {n} *.table.xml and can be used directly",
  "picker.hint": "Click a directory to enter; a number means that directory contains that many *.table.xml files.",
  "picker.descriptorCount": "{n} descriptors",
  "picker.noSubdirs": "No subdirectories",
  "picker.cancel": "Cancel",
  "picker.use": "Use this directory",

  "error.notJson": "The server did not return JSON: {text}",
  "error.selectWorkbook": "Select at least one workbook first",
};

const messages = { zh: zhMessages, en: enMessages };

export function t(key, params) {
  const dict = messages[locale.value] || zhMessages;
  let text = Object.prototype.hasOwnProperty.call(dict, key)
    ? dict[key]
    : (zhMessages[key] ?? key);
  if (params) {
    for (const [name, value] of Object.entries(params)) {
      text = text.split("{" + name + "}").join(String(value));
    }
  }
  return text;
}
