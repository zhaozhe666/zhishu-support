<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import {
  buildAuditQuery, queryAuditLogs, AUDIT_PAGE_SIZES, type AuditLogItem, type AuditLogPage,
} from '@/api/audit'
import { session } from '@/auth'
import PageHeader from '@/components/PageHeader.vue'
import Pagination from '@/components/Pagination.vue'
import StateBlock from '@/components/StateBlock.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import { describeError } from '@/lib/errors'
import { describeDetail, formatDateTime } from '@/lib/format'
import { TIMEOUT, withDeadline } from '@/lib/http'
import {
  auditActionLabels, auditActions, auditOutcomeLabels, auditTargetTypeLabels, auditTargetTypes, labelOf,
} from '@/lib/labels'

const owner = session.value
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

const filters = reactive({ actorId: '', action: '', targetType: '', targetId: '', timeFrom: '', timeTo: '' })
const size = ref(20)
const errors = ref<Record<string, string>>({})
const issue = ref('')
const result = ref<AuditLogPage>()
const loading = ref(false)

async function search(number = 1) {
  const built = buildAuditQuery({ ...filters, page: number, size: size.value })
  errors.value = built.errors
  issue.value = ''
  if (Object.keys(built.errors).length) return
  loading.value = true
  try {
    const data = await queryAuditLogs(built.search, withDeadline(controller.signal, TIMEOUT.normal))
    if (controller.signal.aborted || session.value !== owner) return
    result.value = data
  } catch (error) {
    if (controller.signal.aborted || session.value !== owner) return
    result.value = undefined
    issue.value = describeError(error)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

function reset() {
  filters.actorId = ''
  filters.action = ''
  filters.targetType = ''
  filters.targetId = ''
  filters.timeFrom = ''
  filters.timeTo = ''
  size.value = 20
  void search(1)
}

function actionLabel(item: AuditLogItem): string {
  return labelOf(auditActionLabels as Record<string, string>, item.action, item.action)
}

function targetLabel(item: AuditLogItem): string {
  if (!item.targetType) return '—'
  const type = labelOf(auditTargetTypeLabels as Record<string, string>, item.targetType, item.targetType)
  return item.targetId === null ? type : `${type} #${item.targetId}`
}

function detailPairs(item: AuditLogItem) {
  return describeDetail(item.detail)
}

onMounted(() => void search(1))
</script>

<template>
  <div class="audit">
    <PageHeader title="审计日志" description="按操作者、动作、目标和时间范围查询系统操作记录，按发生时间倒序。">
      <template #actions>
        <button type="button" class="btn btn--secondary" :disabled="loading" @click="search()">刷新当前查询</button>
      </template>
    </PageHeader>

    <form class="panel form form--filters" novalidate @submit.prevent="search(1)">
      <div class="field">
        <label for="audit-actor">操作者 ID</label>
        <input id="audit-actor" v-model="filters.actorId" inputmode="numeric" autocomplete="off"
          :aria-invalid="!!errors.actorId" aria-describedby="audit-actor-issue" />
        <p v-if="errors.actorId" id="audit-actor-issue" class="field__error" role="alert">{{ errors.actorId }}</p>
      </div>

      <div class="field">
        <label for="audit-action">动作</label>
        <select id="audit-action" v-model="filters.action">
          <option value="">全部动作</option>
          <option v-for="code in auditActions" :key="code" :value="code">{{ auditActionLabels[code] }}</option>
        </select>
        <p v-if="errors.action" class="field__error" role="alert">{{ errors.action }}</p>
      </div>

      <div class="field">
        <label for="audit-target-type">目标类型</label>
        <select id="audit-target-type" v-model="filters.targetType">
          <option value="">全部类型</option>
          <option v-for="code in auditTargetTypes" :key="code" :value="code">{{ auditTargetTypeLabels[code] }}</option>
        </select>
        <p v-if="errors.targetType" class="field__error" role="alert">{{ errors.targetType }}</p>
      </div>

      <div class="field">
        <label for="audit-target">目标 ID</label>
        <input id="audit-target" v-model="filters.targetId" inputmode="numeric" autocomplete="off"
          :aria-invalid="!!errors.targetId" aria-describedby="audit-target-issue" />
        <p v-if="errors.targetId" id="audit-target-issue" class="field__error" role="alert">{{ errors.targetId }}</p>
      </div>

      <div class="field">
        <label for="audit-from">开始时间</label>
        <input id="audit-from" v-model="filters.timeFrom" type="datetime-local"
          :aria-invalid="!!errors.timeFrom" aria-describedby="audit-from-issue" />
        <p v-if="errors.timeFrom" id="audit-from-issue" class="field__error" role="alert">{{ errors.timeFrom }}</p>
      </div>

      <div class="field">
        <label for="audit-to">结束时间</label>
        <input id="audit-to" v-model="filters.timeTo" type="datetime-local"
          :aria-invalid="!!errors.timeTo" aria-describedby="audit-to-issue" />
        <p v-if="errors.timeTo" id="audit-to-issue" class="field__error" role="alert">{{ errors.timeTo }}</p>
      </div>

      <div class="field">
        <label for="audit-size">每页条数</label>
        <select id="audit-size" v-model.number="size">
          <option v-for="option in AUDIT_PAGE_SIZES" :key="option" :value="option">{{ option }} 条</option>
        </select>
        <p v-if="errors.size" class="field__error" role="alert">{{ errors.size }}</p>
      </div>

      <div class="form-actions form-actions--filters">
        <button type="submit" class="btn btn--primary" :disabled="loading">查询</button>
        <button type="button" class="btn btn--secondary" :disabled="loading" @click="reset">重置条件</button>
      </div>
    </form>

    <section class="panel">
      <div class="list-tools">
        <h3>查询结果</h3>
        <span v-if="result" class="muted">共 {{ result.total }} 条</span>
      </div>

      <StateBlock v-if="issue" tone="error" :message="issue">
        <button type="button" class="btn btn--secondary" :disabled="loading" @click="search()">重试</button>
      </StateBlock>
      <StateBlock v-else-if="loading && !result" tone="loading" message="正在查询审计日志…" />
      <StateBlock v-else-if="result && !result.items.length" tone="empty" title="没有符合条件的记录"
        message="可以放宽筛选条件或扩大时间范围后重新查询。" />

      <div v-if="result?.items.length" class="table-wrap">
        <table class="data-table">
          <caption class="visually-hidden">审计日志</caption>
          <thead>
            <tr>
              <th scope="col">时间</th>
              <th scope="col">操作者</th>
              <th scope="col">动作</th>
              <th scope="col">目标</th>
              <th scope="col">结果</th>
              <th scope="col">详情</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in result.items" :key="item.id">
              <td data-label="时间">{{ formatDateTime(item.createdAt) }}</td>
              <td data-label="操作者">
                <template v-if="item.actorId !== null">
                  <RouterLink :to="{ path: '/admin/users', query: { userId: String(item.actorId) } }">
                    用户 #{{ item.actorId }}
                  </RouterLink>
                </template>
                <span v-else class="muted">系统</span>
              </td>
              <td data-label="动作">{{ actionLabel(item) }}</td>
              <td data-label="目标">
                <RouterLink v-if="item.targetType === 'USER' && item.targetId !== null"
                  :to="{ path: '/admin/users', query: { userId: String(item.targetId) } }">
                  {{ targetLabel(item) }}
                </RouterLink>
                <span v-else>{{ targetLabel(item) }}</span>
              </td>
              <td data-label="结果">
                <StatusBadge :label="auditOutcomeLabels[item.outcome] ?? item.outcome"
                  :tone="item.outcome === 'SUCCESS' ? 'success' : 'danger'" />
              </td>
              <td data-label="详情">
                <dl v-if="detailPairs(item).length" class="detail-pairs">
                  <div v-for="pair in detailPairs(item)" :key="pair.key">
                    <dt>{{ pair.key }}</dt>
                    <dd>{{ pair.value }}</dd>
                  </div>
                </dl>
                <span v-else class="muted">—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <Pagination v-if="result" :page="result.page" :size="result.size" :total="result.total" :disabled="loading"
        @change="search" />
    </section>
  </div>
</template>
