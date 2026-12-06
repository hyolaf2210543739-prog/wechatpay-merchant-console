/** 生成 trace_id（32 位十六进制），随每个请求透传给后端便于全链路排查 */
export function createTraceId(): string {
  const bytes = new Uint8Array(16)
  const cryptoObj = globalThis.crypto
  if (cryptoObj && typeof cryptoObj.getRandomValues === 'function') {
    cryptoObj.getRandomValues(bytes)
  } else {
    for (let i = 0; i < bytes.length; i += 1) bytes[i] = Math.floor(Math.random() * 256)
  }
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
}

/** 简单防重复提交 key */
export function createIdempotencyKey(): string {
  return createTraceId()
}
