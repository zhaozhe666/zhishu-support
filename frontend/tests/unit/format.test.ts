import { describe, expect, it } from 'vitest'
import {
  describeDetail, formatDateTime, formatFileSize, formatScore, localInputToIso, utf8ByteLength,
} from '@/lib/format'

describe('格式化', () => {
  it('时间按本地时区展示，无效值显示占位符', () => {
    expect(formatDateTime('2026-12-09T06:30:00+08:00')).toContain('2026')
    expect(formatDateTime(null)).toBe('—')
    expect(formatDateTime('not-a-date')).toBe('—')
  })

  it('文件大小与相似度', () => {
    expect(formatFileSize(512)).toBe('512 B')
    expect(formatFileSize(2048)).toBe('2.0 KB')
    expect(formatFileSize(20 * 1024 * 1024)).toBe('20 MB')
    expect(formatFileSize(null)).toBe('—')
    expect(formatScore(0.81234)).toBe('0.812')
    expect(formatScore(null)).toBe('—')
  })

  it('密码长度按 UTF-8 字节计算', () => {
    expect(utf8ByteLength('abc')).toBe(3)
    expect(utf8ByteLength('密码')).toBe(6)
    expect(utf8ByteLength('😀')).toBe(4)
  })

  it('datetime-local 转换为带时区偏移的 ISO 8601 时间', () => {
    const iso = localInputToIso('2026-12-01T08:30')
    expect(iso).toMatch(/^2026-12-01T08:30:00[+-]\d{2}:\d{2}$/)
    expect(new Date(iso!).getTime()).toBe(new Date(2026, 11, 1, 8, 30).getTime())
    expect(localInputToIso('')).toBeUndefined()
    expect(localInputToIso('invalid')).toBeUndefined()
  })

  it('审计详情按键值展示', () => {
    expect(describeDetail({ ticketNo: 'TK-1', count: 2 })).toEqual([
      { key: 'ticketNo', value: 'TK-1' },
      { key: 'count', value: '2' },
    ])
    expect(describeDetail(null)).toEqual([])
    expect(describeDetail('文本')).toEqual([])
  })
})
