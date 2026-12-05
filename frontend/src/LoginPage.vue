<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from './api'
import { allowedEntries, login, loginNotice, logoutState, session } from './auth'

const router = useRouter()
const route = useRoute()
const username = ref('')
const password = ref('')
const errorMessage = ref('')
const busy = ref(false)
const disabled = computed(() => busy.value || logoutState.value !== 'idle')
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

function destination() {
  const next = route.query.next
  return typeof next === 'string' && /^\/(tickets|agent|admin)\/\d+$/.test(next)
    ? next : allowedEntries()[0]?.path
}

// Another tab may log in while this page is idle. A local submit keeps its own return route.
watch([session, busy], ([active, submitting]) => {
  const target = destination()
  if (active && !submitting && target && route.path === '/login') void router.replace(target)
})

async function submit() {
  if (disabled.value || controller.signal.aborted) return
  busy.value = true
  errorMessage.value = ''
  loginNotice.value = ''
  try {
    await login(username.value.trim(), password.value, controller.signal)
    if (controller.signal.aborted || logoutState.value !== 'idle' || !session.value) return
    password.value = ''
    const target = destination()
    if (target) await router.replace(target)
  } catch (error) {
    if (controller.signal.aborted || (error instanceof DOMException && error.name === 'AbortError')) return
    errorMessage.value = error instanceof ApiError
      ? (error.status === 401 ? '用户名或密码不正确。' : error.message)
      : '暂时无法连接服务，请稍后重试。'
  } finally {
    if (!controller.signal.aborted) busy.value = false
  }
}
</script>

<template>
  <form class="login-card panel" @submit.prevent="submit">
    <h1>知枢智能服务</h1>
    <label for="username">用户名</label>
    <input id="username" v-model="username" autocomplete="username" required :disabled="disabled" />
    <label for="password">密码</label>
    <input id="password" v-model="password" type="password" autocomplete="current-password" required :disabled="disabled" />
    <p v-if="errorMessage || loginNotice" class="error" role="alert">{{ errorMessage || loginNotice }}</p>
    <button class="primary" :disabled="disabled">{{ busy ? '正在登录…' : '登录' }}</button>
  </form>
</template>
