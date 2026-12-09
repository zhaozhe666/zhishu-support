import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api'
import {
  describeError, fieldErrors, isAbortError, isNetworkError, isTimeoutError, isUncertainOutcome, retryAfterSeconds,
} from '@/lib/errors'

function apiError(status: number, detail: string, code?: string, problem?: Record<string, unknown>) {
  return new ApiError(status, detail, null, undefined, code, problem)
}

describe('错误分类', () => {
  it('区分取消、超时与断网', () => {
    expect(isAbortError(new DOMException('已取消', 'AbortError'))).toBe(true)
    expect(isTimeoutError(new DOMException('超时', 'TimeoutError'))).toBe(true)
    expect(isNetworkError(new TypeError('Failed to fetch'))).toBe(true)
    expect(isAbortError(new TypeError('Failed to fetch'))).toBe(false)
  })

  it('超时、断网、5xx 与 408 视为结果待核对', () => {
    expect(isUncertainOutcome(new DOMException('超时', 'TimeoutError'))).toBe(true)
    expect(isUncertainOutcome(new TypeError('Failed to fetch'))).toBe(true)
    expect(isUncertainOutcome(apiError(500, '服务器错误'))).toBe(true)
    expect(isUncertainOutcome(apiError(408, '请求超时'))).toBe(true)
    expect(isUncertainOutcome(new Error('未取得有效回执'))).toBe(true)
    expect(isUncertainOutcome(apiError(409, '状态冲突'))).toBe(false)
    expect(isUncertainOutcome(apiError(400, '参数错误'))).toBe(false)
    expect(isUncertainOutcome(new DOMException('已取消', 'AbortError'))).toBe(false)
  })

  it('优先展示服务端中文业务提示', () => {
    expect(describeError(apiError(400, '仅客户可创建工单'))).toBe('仅客户可创建工单')
    expect(describeError(apiError(409, '当前工单状态不允许执行此操作'))).toBe('当前工单状态不允许执行此操作')
    expect(describeError(apiError(403, '无权限访问'))).toBe('无权限访问')
    expect(describeError(apiError(403, 'CSRF 校验失败', 'CSRF_INVALID'))).toBe('安全校验未通过，请刷新页面后重试。')
    expect(describeError(apiError(429, '请求过于频繁'))).toBe('请求过于频繁，请稍后重试。')
    expect(describeError(apiError(503, '服务不可用'))).toBe('服务暂时不可用，请稍后重试。')
    expect(describeError(apiError(404, ''))).toBe('请求的内容不存在或当前账号不可见。')
  })

  it('网络类错误给出可操作的中文提示', () => {
    expect(describeError(new DOMException('超时', 'TimeoutError'))).toBe('请求超时，请检查连接后重试。')
    expect(describeError(new TypeError('Failed to fetch'))).toBe('网络连接失败，请检查连接后重试。')
    expect(describeError(new DOMException('已取消', 'AbortError'))).toBe('操作已取消。')
    expect(describeError(new Error('未知'), '兜底提示')).toBe('兜底提示')
  })

  it('读取字段级错误与限流等待时间', () => {
    const error = apiError(400, '参数校验失败', undefined, {
      errors: [{ field: 'title', message: '标题不能为空' }, { field: 'product', message: '产品不能为空' }],
    })
    expect(fieldErrors(error)).toEqual({ title: '标题不能为空', product: '产品不能为空' })
    expect(fieldErrors(apiError(400, '无字段错误'))).toEqual({})
    expect(retryAfterSeconds(new ApiError(429, '限流', '30'))).toBe(30)
    expect(retryAfterSeconds(apiError(429, '限流'))).toBeNull()
  })
})
