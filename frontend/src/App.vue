<script setup lang="ts">
import { watch } from 'vue'
import { useRouter } from 'vue-router'
import { allowedEntries, coordinationWarning, forgetLocalCredentials, logout, logoutState, recoveryGuardPersisted, retrySession, restoreState, session } from './auth'

const router = useRouter()
watch(session, active => {
  if (!active) void router.replace('/login')
  else if (router.currentRoute.value.path === '/login') {
    const next = router.currentRoute.value.query.next
    const target = typeof next === 'string' && /^\/(tickets|agent|admin)\/\d+$/.test(next)
      ? next : allowedEntries()[0]?.path
    if (target) void router.replace(target)
  }
})
</script>

<template>
  <p v-if="coordinationWarning" class="auth-warning" role="status">{{ coordinationWarning }}</p>
  <main v-if="logoutState !== 'idle'" class="login-layout">
    <section class="login-card panel" aria-labelledby="logout-title">
      <h1 id="logout-title">{{ logoutState === 'pending' ? '正在退出…' : '退出尚未确认' }}</h1>
      <p v-if="logoutState === 'pending'" role="status">已清除本页登录状态，正在向服务端确认退出。</p>
      <template v-else>
        <p class="error" role="alert">本地已退出，服务端撤销未确认。</p>
        <p v-if="recoveryGuardPersisted">已暂停登录恢复，刷新页面也不会自动登录。请恢复网络后重试退出。</p>
        <p v-else>浏览器未能保存退出标记。请保持本页打开，恢复连接后重试退出；暂勿刷新或重新打开页面。</p>
        <button class="primary" @click="logout()">重试退出</button>
        <p>恢复数据库后仍无法确认时，可清除本机凭证重新登录；这不会确认原会话已在服务端撤销。</p>
        <button class="secondary" @click="forgetLocalCredentials()">清除本机凭证并重新登录</button>
      </template>
    </section>
  </main>
  <main v-else-if="restoreState !== 'ready'" class="login-layout">
    <section v-if="restoreState === 'unavailable'" class="login-card panel">
      <p role="status">暂时无法确认登录状态。为避免重复续期，已暂停自动恢复。</p>
      <button class="primary" @click="retrySession">重新验证登录状态</button>
      <button class="secondary" @click="logout()">退出当前会话</button>
    </section>
    <p v-else role="status">正在验证登录状态…</p>
  </main>
  <template v-else-if="session">
    <header class="topbar">
      <div class="topbar-inner">
        <span class="brand">知枢智能服务</span>
        <nav aria-label="角色入口">
          <RouterLink v-for="entry in allowedEntries()" :key="entry.path" :to="entry.path">
            {{ entry.title }}
          </RouterLink>
        </nav>
        <div class="account">
          <span>{{ session.user.username }}</span>
          <button class="quiet" @click="logout()">退出</button>
        </div>
      </div>
    </header>
    <main class="workspace" :class="{ 'agent-detail': $route.meta.role === 'AGENT' && $route.params.id }" :key="session.id">
      <RouterView v-slot="{ Component }">
        <KeepAlive include="CustomerAssistant"><component :is="Component" :key="$route.path" /></KeepAlive>
      </RouterView>
    </main>
  </template>
  <main v-else class="login-layout"><RouterView v-if="$route.path === '/login'" /></main>
</template>
