<script setup lang="ts">
import { watch } from 'vue'
import { useRouter } from 'vue-router'
import { allowedEntries, logout, restoreSession, restoreState, session } from './auth'

const router = useRouter()
watch(session, active => {
  if (!active) void router.replace('/login')
})
</script>

<template>
  <main v-if="restoreState !== 'ready'" class="login-layout">
    <button v-if="restoreState === 'unavailable'" class="primary" @click="restoreSession">无法连接，点击重试</button>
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
    <main class="workspace" :class="{ 'agent-detail': $route.meta.role === 'AGENT' && $route.params.id }" :key="session.user.id">
      <RouterView v-slot="{ Component }">
        <KeepAlive include="CustomerAssistant"><component :is="Component" :key="$route.path" /></KeepAlive>
      </RouterView>
    </main>
  </template>
  <main v-else class="login-layout"><RouterView v-if="$route.path === '/login'" /></main>
</template>
