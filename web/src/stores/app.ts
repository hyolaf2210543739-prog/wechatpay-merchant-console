/** 界面级状态：侧边栏折叠、全局 loading 等 */
import { ref } from 'vue'
import { defineStore } from 'pinia'

const COLLAPSE_KEY = 'wxmc.sidebar.collapsed'

export const useAppStore = defineStore('app', () => {
  const sidebarCollapsed = ref(readCollapsed())
  const pageLoading = ref(false)

  function readCollapsed(): boolean {
    try {
      return globalThis.localStorage?.getItem(COLLAPSE_KEY) === '1'
    } catch {
      return false
    }
  }

  function toggleSidebar(): void {
    sidebarCollapsed.value = !sidebarCollapsed.value
    try {
      globalThis.localStorage?.setItem(COLLAPSE_KEY, sidebarCollapsed.value ? '1' : '0')
    } catch {
      /* 隐私模式下忽略 */
    }
  }

  return { sidebarCollapsed, pageLoading, toggleSidebar }
})
