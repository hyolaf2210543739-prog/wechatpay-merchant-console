/**
 * 门店字段校验（前端侧的唯一实现）。
 *
 * 规则与后端 `Store.CODE_PATTERN` / DDL `VARCHAR(64)` 保持一致：
 * 前端先拦是为了体验（不用等一次 400），**权威判定永远在后端**。
 */
import { STORE_CODE_PATTERN, STORE_NAME_MAX_LENGTH } from '@/api/types'

export const STORE_CODE_HINT = '门店编码需为 6~32 位字母、数字、下划线或中划线'

/** 门店编码校验：返回中文错误文案，合法时返回 null */
export function validateStoreCode(code: string): string | null {
  const value = code.trim()
  if (value === '') return '请输入门店编码'
  if (!STORE_CODE_PATTERN.test(value)) return STORE_CODE_HINT
  return null
}

/** 门店名称校验：返回中文错误文案，合法时返回 null */
export function validateStoreName(name: string): string | null {
  const value = name.trim()
  if (value === '') return '请输入门店名称'
  if (value.length > STORE_NAME_MAX_LENGTH) return `门店名称不能超过 ${STORE_NAME_MAX_LENGTH} 个字符`
  return null
}
