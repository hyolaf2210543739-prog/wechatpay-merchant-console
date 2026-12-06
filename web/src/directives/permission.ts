/**
 * v-permission：按钮级权限。
 *
 * 用法：
 *   <el-button v-permission="'order:fix'">关单</el-button>
 *   <el-button v-permission="['refund:approve', 'refund:create']">…</el-button>  // 任一命中
 *   <el-button v-permission.disable="'order:fix'">关单</el-button>               // 无权限则置灰而非隐藏
 *
 * 实现选择「display:none」而不是「从 DOM 摘掉」：
 * Element Plus 的 el-table（固定列、展开行）依赖在既有锚点之间 insertBefore，
 * 一旦指令在 mounted 阶段把行内按钮替换/删除，表格后续 patch 就会拿到 null 锚点，
 * 抛出 "Cannot read properties of null (reading 'type')"。
 * 隐藏既能让用户看不到不该点的按钮，也不会破坏框架的 diff 结构。
 *
 * 注意：这只是「不给用户看见不该点的按钮」，真正的鉴权永远在后端。
 */
import type { App, Directive, DirectiveBinding } from 'vue'
import { useAuthStore } from '@/stores/auth'

type PermissionValue = string | string[] | undefined

function normalize(value: PermissionValue): string[] {
  if (!value) return []
  return (Array.isArray(value) ? value : [value]).filter(
    (item): item is string => typeof item === 'string' && item !== '',
  )
}

const HIDDEN_FLAG = 'permissionHidden'

function apply(el: HTMLElement, binding: DirectiveBinding<PermissionValue>): void {
  const required = normalize(binding.value)

  // 未声明权限点时一律放行（例如只做展示的按钮）
  if (required.length === 0) {
    restore(el)
    return
  }

  const auth = useAuthStore()
  if (auth.hasPermission(required)) {
    restore(el)
    return
  }

  if (binding.modifiers.disable) {
    el.setAttribute('disabled', 'disabled')
    el.setAttribute('aria-disabled', 'true')
    el.classList.add('is-disabled', 'permission-disabled')
    el.title = '当前账号没有该操作权限'
    el.style.pointerEvents = 'none'
    el.style.opacity = '0.55'
    return
  }

  el.style.display = 'none'
  el.setAttribute('aria-hidden', 'true')
  el.dataset[HIDDEN_FLAG] = 'true'
}

/** 权限被授予后（例如切换账号/刷新 profile）把元素恢复显示 */
function restore(el: HTMLElement): void {
  if (el.dataset[HIDDEN_FLAG] !== 'true') return
  el.style.display = ''
  el.removeAttribute('aria-hidden')
  delete el.dataset[HIDDEN_FLAG]
}

export const permissionDirective: Directive<HTMLElement, PermissionValue> = {
  mounted: apply,
  updated: apply,
}

export function setupPermissionDirective(app: App): void {
  app.directive('permission', permissionDirective)
}

export default setupPermissionDirective
