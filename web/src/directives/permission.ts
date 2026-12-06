/**
 * v-permission：按钮级权限。
 *
 * 用法：
 *   <el-button v-permission="'order:close'">关单</el-button>
 *   <el-button v-permission="['refund:approve', 'refund:create']">…</el-button>  // 任一命中
 *   <el-button v-permission.disable="'order:close'">关单</el-button>            // 无权限则置灰而非移除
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

function apply(el: HTMLElement, binding: DirectiveBinding<PermissionValue>): void {
  const required = normalize(binding.value)
  // 未声明权限点时一律放行（例如只做展示的按钮）
  if (required.length === 0) return

  const auth = useAuthStore()
  if (auth.hasPermission(required)) return

  if (binding.modifiers.disable) {
    el.setAttribute('disabled', 'disabled')
    el.setAttribute('aria-disabled', 'true')
    el.classList.add('is-disabled', 'permission-disabled')
    el.title = '当前账号没有该操作权限'
    el.style.pointerEvents = 'none'
    el.style.opacity = '0.55'
    return
  }

  el.parentNode?.removeChild(el)
}

export const permissionDirective: Directive<HTMLElement, PermissionValue> = {
  mounted: apply,
  updated: apply,
}

export function setupPermissionDirective(app: App): void {
  app.directive('permission', permissionDirective)
}

export default setupPermissionDirective
