import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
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

  app.use(ElementPlus, { locale: zhCn })
  setupPermissionDirective(app)
  app.use(router)
  await router.isReady()
  app.mount('#app')
}

void bootstrap()
