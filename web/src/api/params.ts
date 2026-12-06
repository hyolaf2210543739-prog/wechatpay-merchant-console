/**
 * 查询参数清洗。
 *
 * 后端用 Spring 的 `List<String>` 接收多值参数，单个值用逗号分隔即可被拆分，
 * 因此数组统一 `join(',')`；空值/空数组一律丢弃，避免 `status=` 这种空条件。
 */
export function cleanParams<T extends object>(input: T): Record<string, unknown> {
  const output: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(input)) {
    if (value === undefined || value === null || value === '') continue
    if (Array.isArray(value)) {
      const items = value.filter((item) => item !== undefined && item !== null && item !== '')
      if (items.length === 0) continue
      output[key] = items.join(',')
      continue
    }
    output[key] = value
  }
  return output
}
