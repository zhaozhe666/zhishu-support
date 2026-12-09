<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ApiError } from '@/api'
import {
  createUser, listAssignableAgents, orderRoles, setUserRoles, setUserStatus, validateNewUser, validateRoles,
  USER_STATUSES, type AssignableAgent, type UserAccount, type UserStatus,
} from '@/api/users'
import { refreshCurrentUser, session } from '@/auth'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import { describeError, isUncertainOutcome } from '@/lib/errors'
import { confirmDialog, notify } from '@/lib/feedback'
import { TIMEOUT, withDeadline } from '@/lib/http'
import { userStatusLabels } from '@/lib/labels'
import { ROLES, roleLabel, roleSummary } from '@/lib/roles'

const owner = session.value!
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

const currentUser = computed(() => session.value?.user)

const newUsername = ref('')
const newPassword = ref('')
const createErrors = ref<Record<string, string>>({})
const createIssue = ref('')
const creating = ref(false)
const created = ref<UserAccount>()

const targetId = ref('')
const targetRoles = ref<string[]>([])
const targetStatus = ref<UserStatus>('ENABLED')
const manageErrors = ref<Record<string, string>>({})
const manageIssue = ref('')
const manageUncertain = ref(false)
const managing = ref(false)
const managed = ref<UserAccount>()

const agents = ref<AssignableAgent[]>([])
const agentsIssue = ref('')
const loadingAgents = ref(false)

function signal() {
  return withDeadline(controller.signal, TIMEOUT.normal)
}

async function loadAgents() {
  loadingAgents.value = true
  agentsIssue.value = ''
  try {
    agents.value = await listAssignableAgents(signal())
  } catch (error) {
    agents.value = []
    agentsIssue.value = describeError(error)
  } finally {
    if (!controller.signal.aborted) loadingAgents.value = false
  }
}

async function submitCreate() {
  if (creating.value) return
  const errors = validateNewUser(newUsername.value, newPassword.value)
  createErrors.value = errors
  createIssue.value = ''
  if (Object.keys(errors).length) return
  creating.value = true
  try {
    const user = await createUser(newUsername.value.trim(), newPassword.value, signal())
    if (session.value !== owner) return
    created.value = user
    newUsername.value = ''
    newPassword.value = ''
    notify(`账号「${user.username}」已创建，默认绑定客户角色。`, 'success')
    void loadAgents()
  } catch (error) {
    if (session.value !== owner) return
    createIssue.value = isUncertainOutcome(error)
      ? `${describeError(error)} 结果待核对：请在审计日志中确认是否已创建账号，避免重复创建。`
      : describeError(error)
  } finally {
    if (!controller.signal.aborted) creating.value = false
  }
}

function parseTargetId(): number | null {
  const raw = targetId.value.trim()
  if (!/^\d+$/.test(raw) || Number(raw) < 1) {
    manageErrors.value = { targetId: '请填写正整数用户 ID。' }
    return null
  }
  return Number(raw)
}

async function submitRoles() {
  if (managing.value) return
  manageErrors.value = {}
  manageIssue.value = ''
  manageUncertain.value = false
  const id = parseTargetId()
  if (id === null) return
  const roleIssue = validateRoles(targetRoles.value)
  if (roleIssue) {
    manageErrors.value = { roles: roleIssue }
    return
  }
  const roles = orderRoles(targetRoles.value)
  const confirmed = await confirmDialog({
    title: '确认替换角色',
    message: `将用户 #${id} 的全部角色替换为：${roles.map(roleLabel).join('、')}。角色变更会使该账号已签发的登录会话失效。`,
    confirmLabel: '替换角色',
    tone: 'danger',
  })
  if (!confirmed) return
  managing.value = true
  try {
    const user = await setUserRoles(id, roles, signal())
    if (session.value !== owner) return
    managed.value = user
    notify(`用户 #${user.id} 的角色已更新。`, 'success')
    void loadAgents()
    if (user.id === owner.user.id) await refreshCurrentUser()
  } catch (error) {
    if (session.value !== owner) return
    manageUncertain.value = isUncertainOutcome(error)
    manageIssue.value = manageUncertain.value
      ? `${describeError(error)} 结果待核对：请在审计日志中确认角色变更是否已生效。`
      : describeError(error)
    if (error instanceof ApiError && error.status === 403) await refreshCurrentUser()
  } finally {
    if (!controller.signal.aborted) managing.value = false
  }
}

async function submitStatus() {
  if (managing.value) return
  manageErrors.value = {}
  manageIssue.value = ''
  manageUncertain.value = false
  const id = parseTargetId()
  if (id === null) return
  const disabling = targetStatus.value === 'DISABLED'
  const confirmed = await confirmDialog({
    title: disabling ? '确认停用账号' : '确认启用账号',
    message: disabling
      ? `停用后用户 #${id} 无法登录，已签发的登录会话会立即失效。`
      : `启用后用户 #${id} 可以重新登录。`,
    confirmLabel: disabling ? '停用账号' : '启用账号',
    tone: disabling ? 'danger' : 'primary',
  })
  if (!confirmed) return
  managing.value = true
  try {
    const user = await setUserStatus(id, targetStatus.value, signal())
    if (session.value !== owner) return
    managed.value = user
    notify(`用户 #${user.id} 的账号状态已更新为${userStatusLabels[user.status] ?? user.status}。`, 'success')
    void loadAgents()
  } catch (error) {
    if (session.value !== owner) return
    manageUncertain.value = isUncertainOutcome(error)
    manageIssue.value = manageUncertain.value
      ? `${describeError(error)} 结果待核对：请在审计日志中确认账号状态变更是否已生效。`
      : describeError(error)
    if (error instanceof ApiError && error.status === 403) await refreshCurrentUser()
  } finally {
    if (!controller.signal.aborted) managing.value = false
  }
}

function useAgentId(id: number) {
  targetId.value = String(id)
  manageErrors.value = {}
  manageIssue.value = ''
  manageUncertain.value = false
}

onMounted(() => {
  // 从审计日志跳转过来时预填用户 ID，便于直接调整该账号。
  const preset = useRoute().query.userId
  if (typeof preset === 'string' && /^\d+$/.test(preset)) targetId.value = preset
  void loadAgents()
})
</script>

<template>
  <div class="users">
    <PageHeader title="账号与角色" description="创建账号，并按用户 ID 调整角色与启用状态。所有变更都会记入审计日志。">
      <template #actions>
        <RouterLink class="btn btn--secondary" to="/admin/audit-logs">查看审计日志</RouterLink>
      </template>
    </PageHeader>

    <section v-if="currentUser" class="panel">
      <h3>当前登录账号</h3>
      <dl class="meta-grid">
        <div><dt>用户 ID</dt><dd>{{ currentUser.id }}</dd></div>
        <div><dt>用户名</dt><dd>{{ currentUser.username }}</dd></div>
        <div><dt>角色</dt><dd>{{ roleSummary(currentUser.roles) }}</dd></div>
      </dl>
      <p class="muted">接口未提供按 ID 查询用户资料，本页的修改结果以服务端返回为准。</p>
    </section>

    <div class="users__grid">
      <section class="panel">
        <h3>创建账号</h3>
        <form class="form" novalidate @submit.prevent="submitCreate">
          <div class="field">
            <label for="new-username">用户名</label>
            <input id="new-username" v-model="newUsername" maxlength="50" autocomplete="off" required
              :aria-invalid="!!createErrors.username" aria-describedby="new-username-issue" />
            <p v-if="createErrors.username" id="new-username-issue" class="field__error" role="alert">
              {{ createErrors.username }}
            </p>
          </div>
          <div class="field">
            <label for="new-password">初始密码</label>
            <input id="new-password" v-model="newPassword" type="password" autocomplete="new-password" required
              :aria-invalid="!!createErrors.password" aria-describedby="new-password-issue" />
            <p class="field__hint muted">密码按 UTF-8 编码最多 72 字节；新账号默认启用并绑定客户角色。</p>
            <p v-if="createErrors.password" id="new-password-issue" class="field__error" role="alert">
              {{ createErrors.password }}
            </p>
          </div>
          <p v-if="createIssue" class="notice notice--error" role="alert">{{ createIssue }}</p>
          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="creating">
              {{ creating ? '正在创建…' : '创建账号' }}
            </button>
          </div>
        </form>
        <div v-if="created" class="notice notice--success" role="status">
          <p class="notice__title">已创建账号</p>
          <p>用户 ID {{ created.id }} · {{ created.username }} · {{ userStatusLabels[created.status] ?? created.status }}
            · {{ roleSummary(created.roles) }}</p>
          <button type="button" class="btn btn--secondary" @click="useAgentId(created.id)">填入管理表单</button>
        </div>
      </section>

      <section class="panel">
        <h3>调整角色与账号状态</h3>
        <form class="form" novalidate @submit.prevent>
          <div class="field">
            <label for="target-user-id">用户 ID</label>
            <input id="target-user-id" v-model="targetId" inputmode="numeric" autocomplete="off" required
              :aria-invalid="!!manageErrors.targetId" aria-describedby="target-id-issue" />
            <p class="field__hint muted">可从下方客服名单、创建结果或审计日志中取得用户 ID。</p>
            <p v-if="manageErrors.targetId" id="target-id-issue" class="field__error" role="alert">
              {{ manageErrors.targetId }}
            </p>
          </div>

          <fieldset class="field field--fieldset">
            <legend>角色（提交后替换该用户的全部角色）</legend>
            <label v-for="role in ROLES" :key="role" class="checkbox">
              <input v-model="targetRoles" type="checkbox" :value="role" />
              <span>{{ roleLabel(role) }}</span>
            </label>
            <p v-if="manageErrors.roles" class="field__error" role="alert">{{ manageErrors.roles }}</p>
          </fieldset>

          <div class="field">
            <label for="target-status">账号状态</label>
            <select id="target-status" v-model="targetStatus">
              <option v-for="status in USER_STATUSES" :key="status" :value="status">
                {{ userStatusLabels[status] }}
              </option>
            </select>
          </div>

          <p v-if="manageIssue" class="notice notice--error" role="alert">
            <span>{{ manageIssue }}</span>
            <RouterLink v-if="manageUncertain" class="btn btn--secondary" to="/admin/audit-logs">前往审计日志核对</RouterLink>
          </p>

          <div class="form-actions">
            <button type="button" class="btn btn--primary" :disabled="managing" @click="submitRoles">
              {{ managing ? '正在提交…' : '保存角色' }}
            </button>
            <button type="button" class="btn btn--secondary" :disabled="managing" @click="submitStatus">
              保存账号状态
            </button>
          </div>
        </form>
        <div v-if="managed" class="notice notice--success" role="status">
          <p class="notice__title">服务端返回的最新资料</p>
          <p>用户 ID {{ managed.id }} · {{ managed.username }} · {{ userStatusLabels[managed.status] ?? managed.status }}
            · {{ roleSummary(managed.roles) }}</p>
        </div>
      </section>
    </div>

    <section class="panel">
      <div class="list-tools">
        <h3>启用中的客服</h3>
        <button type="button" class="btn btn--secondary" :disabled="loadingAgents" @click="loadAgents">刷新名单</button>
      </div>
      <StateBlock v-if="agentsIssue" tone="error" :message="agentsIssue" />
      <StateBlock v-else-if="loadingAgents && !agents.length" tone="loading" message="正在读取客服名单…" />
      <StateBlock v-else-if="!agents.length" tone="empty" message="暂无启用中的客服账号。" />
      <ul v-else class="agent-list">
        <li v-for="agent in agents" :key="agent.id" class="agent-list__item">
          <span class="agent-list__name">{{ agent.username }}</span>
          <StatusBadge :label="`ID ${agent.id}`" tone="neutral" />
          <span class="muted">未关闭 {{ agent.openTicketCount }} 单</span>
          <button type="button" class="btn btn--quiet" @click="useAgentId(agent.id)">填入管理表单</button>
        </li>
      </ul>
      <p class="muted">客服名单来自可指派客服接口，仅包含启用且具有客服角色的账号。</p>
    </section>
  </div>
</template>
