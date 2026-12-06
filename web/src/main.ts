import { createApp } from 'vue'
import { createPinia } from 'pinia'

/**
 * Element Plus 改为按需导入（见 vite.element-plus.ts），组件与样式都由
 * unplugin-vue-components / unplugin-auto-import 在编译期逐个注入，
 * 因此这里不再 `app.use(ElementPlus)`，也不再引入 `element-plus/dist/index.css`。
 *
 * 但有一类组件不走模板解析，解析器注入不到它们的样式：
 * 函数式调用的 ElMessage / ElMessageBox / ElNotification / ElLoading。
 * 少了这几行，线上表现是「弹窗能弹出来、样式全丢」—— 所以必须显式补齐。
 * （locale 由 App.vue 的 <el-config-provider> 提供，z-index 同样在那里设置。）
 */
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'
import 'element-plus/es/components/notification/style/css'
import 'element-plus/es/components/loading/style/css'
// 主题变量（--el-color-primary: #07c160）与全局样式；必须排在 element 样式之后才能生效
import '@/styles/index.css'

import App from './App.vue'
import router, { installAuthLostHandler, installMfaRequiredHandler } from './router'
import { setupPermissionDirective } from './directives/permission'
import { http } from './api/http'
import { useAuthStore } from './stores/auth'

/**
 * 启动顺序很重要：
 * 1) 先装 Pinia（store 是路由守卫与会话恢复的依赖）；
 * 2) Mock 模式下用 axios adapter 接管全部请求（动态 import，生产不下载）；
 * 3) 用刷新令牌尝试恢复会话，再启动路由，避免刷新页面时闪一下登录页；
 * 4) 最后挂载。
 */
async function bootstrap(): Promise<void> {
  const app = createApp(App)
  app.use(createPinia())

  if (import.meta.env.VITE_USE_MOCK === 'true') {
    const { installMockAdapter } = await import('./api/mock')
    installMockAdapter(http)
  }

  installAuthLostHandler()
  installMfaRequiredHandler()

  const auth = useAuthStore()
  await auth.bootstrapSession()

  setupPermissionDirective(app)
  app.use(router)
  await router.isReady()
  app.mount('#app')
}

void bootstrap()
