import { get, post } from './http'
import { cleanParams } from './params'
import type {
  CodeLabel,
  CreateRolePayload,
  CreateUserPayload,
  DataScopeType,
  PermissionView,
  RoleView,
  UserView,
} from './types'

export interface UserListQuery {
  /** 后端用 limit + offset（用户数量少，不分页也无所谓） */
  limit?: number
  offset?: number
}

/** 注意：返回**纯数组**，不是游标分页 */
export async function listUsers(query: UserListQuery = {}): Promise<UserView[]> {
  return get<UserView[]>('/users', {
    params: cleanParams({ limit: query.limit ?? 100, offset: query.offset ?? 0 }),
  })
}

export async function createUser(payload: CreateUserPayload): Promise<UserView> {
  return post<UserView>('/users', payload)
}

export async function disableUser(id: number, reason: string): Promise<void> {
  await post<void>(`/users/${id}/disable`, { reason })
}

export async function enableUser(id: number): Promise<void> {
  await post<void>(`/users/${id}/enable`)
}

/** 管理员重置密码：直接指定新口令（后端不再回显临时密码） */
export async function resetUserPassword(id: number, newPassword: string): Promise<void> {
  await post<void>(`/users/${id}/reset-password`, { newPassword })
}

export async function replaceUserRoles(id: number, roleCodes: string[]): Promise<void> {
  await post<void>(`/users/${id}/roles`, { roleCodes })
}

/* ---- 角色与权限 ---- */

export async function listRoles(): Promise<RoleView[]> {
  return get<RoleView[]>('/roles')
}

export async function createRole(payload: CreateRolePayload): Promise<RoleView> {
  return post<RoleView>('/roles', payload)
}

/** 权限点字典：后端给 {code,label}，label 即中文名 */
export async function listPermissions(): Promise<PermissionView[]> {
  return get<PermissionView[]>('/permissions')
}

export type { CodeLabel, DataScopeType }
