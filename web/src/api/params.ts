/** 查询参数清洗：丢掉 undefined / null / 空字符串，避免后端收到 `status=` 这类空条件 */
export function cleanParams<T extends object>(input: T): Record<string, unknown> {
  const output: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(input)) {
    if (value === undefined || value === null || value === '') continue
    output[key] = value
  }
  return output
}
