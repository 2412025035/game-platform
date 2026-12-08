import { createApp } from "vue";
import ElementPlus from "element-plus";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import "element-plus/dist/index.css";
import "./style.css";
import App from "./App.vue";

// 这里只给「命令式组件」一个默认语言（ElMessageBox 等不在组件树里，拿不到
// el-config-provider 的上下文；它们的按钮文案我们都在调用处显式传了）。
// 页面里所有组件跟随 App.vue 的 el-config-provider，可运行时切换中 / 英。
createApp(App).use(ElementPlus, { locale: zhCn }).mount("#app");
