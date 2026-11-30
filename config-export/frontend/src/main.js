import { createApp } from "vue";
import ElementPlus from "element-plus";
import zhCn from "element-plus/es/locale/lang/zh-cn";
import "element-plus/dist/index.css";
import "./style.css";
import App from "./App.vue";

// 中文语言包：分页、空状态、对话框按钮的默认文案都是中文（这个工具的使用者是策划）。
createApp(App).use(ElementPlus, { locale: zhCn }).mount("#app");
