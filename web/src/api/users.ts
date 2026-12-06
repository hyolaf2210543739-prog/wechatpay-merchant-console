import { get, patch, post, put } from './http'
import { cleanParams } from './params'
import type {
  CursorPage,
  DataScope,
  PermissionItem,
  RoleItem,
  RoleUpsertPayload,
  UserCreatePayload,
  UserItem,
  UserPatchPayload,
} from './types'

export interface UserListQuery {
  cursor?: string | null
  limit?: number
  keyword?: string
  status?: string
}

export async function listUsers(query: UserListQuery = {}): Promise<CursorPage<UserItem>> {
  return get<CursorPage<UserItem>>('/users', {
    params: cleanParams({ ...query, limit: query.limit ?? 20 }),
  })
}

export async function createUser(payload: UserCreatePayload): Promise<UserItem> {
  return post<UserItem>('/users', payload)
}

export async function patchUser(id: string, payload: UserPatchPayload): Promise<UserItem> {
  return patch<UserItem>(`/users/${encodeURIComponent(id)}`, payload)
}

export async function resetUserPassword(id: string): Promise<{ tempPassword: string }> {
  return post<{ tempPassword: string }>(`/users/${encodeURIComponent(id)}/reset-password`)
}

export async function assignUserRoles(id: string, roleCodes: string[]): Promise<void> {
  await post<void>(`/users/${encodeURIComponent(id)}/roles`, { roleCodes })
}

export async function listRoles(): Promise<RoleItem[]> {
  return get<RoleItem[]>('/roles')
}

export async function createRole(code: string, payload: RoleUpsertPayload): Promise<RoleItem> {
  return post<RoleItem>('/roles', { code, ...payload })
}

export async function updateRole(code: string, payload: RoleUpsertPayload): Promise<RoleItem> {
  return put<RoleItem>(`/roles/${encodeURIComponent(code)}`, payload)
}

export async function listPermissions(): Promise<PermissionItem[]> {
  return get<PermissionItem[]>('/permissions')
}

export type { DataScope }
