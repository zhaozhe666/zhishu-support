import { call, json, query, receiptError, TIMEOUT } from '@/lib/http'
import type { DocumentStatus } from '@/lib/labels'

export interface KnowledgeDocument {
  id: number
  name: string
  fileType: 'PDF' | 'TXT' | 'MARKDOWN'
  fileSize: number
  status: DocumentStatus
  uploaderId: number
  embeddingModel: string
  errorMessage: string | null
  createdAt: string
  updatedAt: string
  processingVersion: number
  customerPublishedVersion: number | null
}

export interface KnowledgePage {
  items: KnowledgeDocument[]
  page: number
  size: number
  total: number
}

export interface UploadedDocument {
  id: number
  name: string
  fileType: 'PDF' | 'TXT' | 'MARKDOWN'
  fileSize: number
  status: string
  chunkCount: number
}

export const ACCEPTED_EXTENSIONS = ['.pdf', '.txt', '.md', '.markdown']

/** 仅做提示性检查：文件类型与大小最终由服务端校验。 */
export function describeFileIssue(file: File): string {
  const name = file.name.toLowerCase()
  if (!ACCEPTED_EXTENSIONS.some(extension => name.endsWith(extension))) {
    return '仅支持 PDF、TXT 和 Markdown 文件。'
  }
  if (file.size === 0) return '文件内容为空。'
  return ''
}

export async function listDocuments(page: number, size: number, signal?: AbortSignal): Promise<KnowledgePage> {
  const response = await call('/knowledge/documents' + query({ page, size }), { signal })
  const result = await json<KnowledgePage>(response)
  if (!Array.isArray(result.items)) throw receiptError('知识文档列表响应异常')
  return result
}

export async function uploadDocument(file: File, signal?: AbortSignal): Promise<UploadedDocument> {
  const data = new FormData()
  data.append('file', file)
  const response = await call('/knowledge/documents', { method: 'POST', body: data, signal }, TIMEOUT.knowledge)
  const uploaded = await json<UploadedDocument>(response)
  if (response.status !== 201 || !Number.isSafeInteger(uploaded?.id) || uploaded.id <= 0) {
    throw receiptError('上传回执异常')
  }
  return uploaded
}

async function expectDocument(response: Response, id: number): Promise<KnowledgeDocument> {
  const document = await json<KnowledgeDocument>(response)
  if (response.status !== 200 || String(document?.id) !== String(id)) throw receiptError('文档回执异常')
  return document
}

export async function setDocumentEnabled(id: number, enabled: boolean, signal?: AbortSignal): Promise<KnowledgeDocument> {
  const response = await call(`/knowledge/documents/${id}/status`, {
    method: 'PUT', body: JSON.stringify({ enabled }), signal,
  })
  return expectDocument(response, id)
}

export async function setDocumentVisibility(id: number, published: boolean, processingVersion: number | undefined,
  signal?: AbortSignal): Promise<KnowledgeDocument> {
  const body: { published: boolean; processingVersion?: number } = { published }
  if (published) body.processingVersion = processingVersion
  const response = await call(`/knowledge/documents/${id}/visibility`, {
    method: 'PUT', body: JSON.stringify(body), signal,
  })
  return expectDocument(response, id)
}

export async function reprocessDocument(id: number, signal?: AbortSignal): Promise<UploadedDocument> {
  const response = await call(`/knowledge/documents/${id}/reprocess`, { method: 'POST', signal }, TIMEOUT.knowledge)
  const uploaded = await json<UploadedDocument>(response)
  if (response.status !== 200 || String(uploaded?.id) !== String(id)) throw receiptError('重新处理回执异常')
  return uploaded
}
