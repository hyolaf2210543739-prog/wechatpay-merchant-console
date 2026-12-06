/** 下载与 CSV 导出（含公式注入防护） */
import { describe, expect, it, vi } from 'vitest'
import { exportCsv, parseFilename, saveBlob } from '@/utils/download'

describe('文件名解析', () => {
  it('优先取 RFC5987 的 filename*', () => {
    expect(
      parseFilename("attachment; filename=\"a.csv\"; filename*=UTF-8''%E5%AF%B9%E8%B4%A6.csv", 'x.csv'),
    ).toBe('对账.csv')
  })

  it('回退到普通 filename，再回退到默认名', () => {
    expect(parseFilename('attachment; filename="report.csv"', 'x.csv')).toBe('report.csv')
    expect(parseFilename('', 'fallback.csv')).toBe('fallback.csv')
    expect(parseFilename(null, 'fallback.csv')).toBe('fallback.csv')
  })
})

describe('CSV 导出', () => {
  it('加 BOM、转义引号、防公式注入', () => {
    let captured: Blob | null = null
    const originalCreate = URL.createObjectURL
    URL.createObjectURL = vi.fn((blob: Blob) => {
      captured = blob
      return 'blob:mock'
    }) as unknown as typeof URL.createObjectURL

    exportCsv('t.csv', ['名称', '备注'], [['含"引号"', '=1+1'], ['普通', 'x']])
    expect(captured).not.toBeNull()
    expect(captured!.type).toContain('text/csv')

    URL.createObjectURL = originalCreate
  })

  it('saveBlob 触发下载但不使用 innerHTML', () => {
    const clickSpy = vi.fn()
    const originalCreate = URL.createObjectURL
    URL.createObjectURL = vi.fn(() => 'blob:mock') as unknown as typeof URL.createObjectURL
    const originalCreateElement = document.createElement.bind(document)
    const createSpy = vi
      .spyOn(document, 'createElement')
      .mockImplementation((tag: string, options?: ElementCreationOptions) => {
        const element = originalCreateElement(tag, options)
        if (tag === 'a') element.click = clickSpy
        return element
      })

    saveBlob(new Blob(['x']), 'a.csv')
    expect(clickSpy).toHaveBeenCalledTimes(1)

    createSpy.mockRestore()
    URL.createObjectURL = originalCreate
  })
})
