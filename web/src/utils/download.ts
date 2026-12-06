/**
 * 文件下载 / 导出工具。
 * 全部走 Blob + URL.createObjectURL，不经过 innerHTML，也不依赖后端额外域名。
 */

/** 从 Content-Disposition 里取文件名，取不到用兜底名 */
export function parseFilename(disposition: string | null | undefined, fallback: string): string {
  if (!disposition) return fallback
  const utf8 = /filename\*=UTF-8''([^;]+)/i.exec(disposition)
  if (utf8 && utf8[1]) {
    try {
      return decodeURIComponent(utf8[1])
    } catch {
      return fallback
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(disposition)
  return plain && plain[1] ? plain[1] : fallback
}

/** 触发浏览器下载 */
export function saveBlob(blob: Blob, filename: string): void {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.rel = 'noopener'
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  // 交给浏览器处理完再回收
  setTimeout(() => URL.revokeObjectURL(url), 0)
}

/**
 * 导出 CSV。
 * - 加 UTF-8 BOM，Excel 打开不乱码；
 * - 字段一律加双引号并转义，避免公式注入（=、+、-、@ 开头前置单引号）。
 */
export function exportCsv(filename: string, headers: string[], rows: Array<Array<string | number>>): void {
  const escapeCell = (raw: string | number): string => {
    let cell = raw === null || raw === undefined ? '' : String(raw)
    if (/^[=+\-@\t\r]/.test(cell)) cell = `'${cell}`
    return `"${cell.replace(/"/g, '""')}"`
  }
  const lines = [headers.map(escapeCell).join(','), ...rows.map((row) => row.map(escapeCell).join(','))]
  const content = `\uFEFF${lines.join('\r\n')}\r\n`
  saveBlob(new Blob([content], { type: 'text/csv;charset=utf-8' }), filename)
}
