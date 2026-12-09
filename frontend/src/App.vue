<script setup lang="ts">
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import ToastHost from '@/components/ToastHost.vue'
import {
  allowedEntries, coordinationWarning, defaultPath, forgetLocalCredentials, logout, logoutState, permissionNotice,
  recoveryGuardPersisted, restoreState, retrySession, session, type NavEntry,
} from '@/auth'
import { confirmDialog } from '@/lib/feedback'
import { roleSummary } from '@/lib/roles'

const route = useRoute()
const router = useRouter()
const user = computed(() => session.value?.user)
const entries = computed(() => allowedEntries())

function isActive(entry: NavEntry): boolean {
  if (route.path === entry.path) return true
  if (!route.path.startsWith(`${entry.path}/`)) return false
  // 存在更具体的导航项时，由更具体的项高亮。
  return !entries.value.some(other => other !== entry
    && (route.path === other.path || route.path.startsWith(`${other.path}/`)))
}

watch(session, active => {
  if (!active) {
    void router.replace('/login')
    return
  }
  if (route.path === '/login') {
    const next = route.query.next
    const target = typeof next === 'string' && next.startsWith('/') && !next.startsWith('//') ? next : defaultPath()
    if (target) void router.replace(target)
  }
})

// 角色在服务端被调整后，当前页面可能已经不可访问。
watch(() => user.value?.roles.join(','), () => {
  const required = route.meta.role
  if (required && !user.value?.roles.includes(String(required))) void router.replace(defaultPath() ?? '/login')
})

async function confirmLogout() {
  const confirmed = await confirmDialog({
    title: '退出登录',
    message: '退出后本页的登录状态和尚未提交的草稿都会被清除。',
    confirmLabel: '退出登录',
  })
  if (confirmed) await logout()
}
</script>

<template>
  <a class="skip-link" href="#main">跳到主要内容</a>

  <p v-if="coordinationWarning" class="banner banner--warning" role="status">{{ coordinationWarning }}</p>

  <main v-if="logoutState === 'unconfirmed'" class="auth-layout">
    <section class="panel login-card" role="alert">
      <h1>退出结果待确认</h1>
      <p class="muted">服务端没有确认退出成功，登录状态可能仍然有效。</p>
      <p v-if="!recoveryGuardPersisted" class="notice notice--warning">
        当前浏览器无法保存退出标记；请选择“放弃本页并重新登录”。
      </p>
      <div class="form-actions">
        <button type="button" class="btn btn--primary" @click="logout">重试退出</button>
        <button type="button" class="btn btn--secondary" @click="forgetLocalCredentials">放弃本页并重新登录</button>
      </div>
    </section>
  </main>

  <main v-else-if="logoutState === 'pending'" class="auth-layout">
    <section class="panel login-card" role="status">
      <h1>正在退出</h1>
      <p class="muted">正在向服务端确认退出，请稍候。</p>
    </section>
  </main>

  <main v-else-if="restoreState === 'checking' || restoreState === 'idle'" class="auth-layout">
    <section class="panel login-card" role="status">
      <h1>正在确认登录状态</h1>
      <p class="muted">正在与服务器核对当前会话，请稍候。</p>
    </section>
  </main>

  <main v-else-if="restoreState === 'unavailable'" class="auth-layout">
    <section class="panel login-card" role="alert">
      <h1>暂时无法确认登录状态</h1>
      <p class="muted">认证服务未响应。已确认本机没有任何持久化的登录凭证，但服务端会话可能仍然有效。</p>
      <button type="button" class="btn btn--primary" @click="retrySession">重试</button>
    </section>
  </main>

  <template v-else-if="session && user">
    <header class="topbar">
      <div class="topbar__inner">
        <RouterLink class="brand" to="/">
          <span class="brand__mark" aria-hidden="true"></span>
          知枢智能服务
        </RouterLink>
        <nav class="topnav" aria-label="主导航">
          <RouterLink v-for="entry in entries" :key="entry.path" :to="entry.path" class="topnav__link"
            :class="{ 'is-active': isActive(entry) }" :aria-current="isActive(entry) ? 'page' : undefined">
            {{ entry.title }}
          </RouterLink>
        </nav>
        <div class="account">
          <span class="account__avatar" aria-hidden="true">{{ user.username.slice(0, 1) }}</span>
          <span class="account__name">{{ user.username }}</span>
          <span class="account__roles">{{ roleSummary(user.roles) }}</span>
          <button type="button" class="btn btn--quiet" @click="confirmLogout">退出</button>
        </div>
      </div>
    </header>

    <p v-if="permissionNotice" class="banner banner--info" role="status">
      <span>{{ permissionNotice }}</span>
      <button type="button" class="btn btn--quiet" @click="permissionNotice = ''">知道了</button>
    </p>

    <main id="main" class="workspace" :key="session.id">
      <RouterView v-slot="{ Component }">
        <KeepAlive include="AssistantView">
          <component :is="Component" :key="route.path" />
        </KeepAlive>
      </RouterView>
    </main>
  </template>

  <main v-else id="main" class="auth-layout">
    <RouterView v-if="route.path === '/login'" />
  </main>

  <ConfirmDialog />
  <ToastHost />
</template>
