<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from './api'
import { allowedEntries, login, loginNotice } from './auth'

const router = useRouter()
const route = useRoute()
const username = ref('')
const password = ref('')
const errorMessage = ref('')
const busy = ref(false)
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

async function submit() {
  if (busy.value) return
  busy.value = true
  errorMessage.value = ''
  loginNotice.value = ''
  try {
    await login(username.value.trim(), password.value, controller.signal)
    password.value = ''
    const next = route.query.next
    const ticket = typeof next === 'string' && /^\/(tickets|agent|admin)\/\d+$/.test(next) ? next : undefined
    await router.replace(ticket ?? allowedEntries()[0].path)
  } catch (error) {
    errorMessage.value = error instanceof ApiError
      ? (error.status === 401 ? '用户名或密码不正确。' : error.message)
      : '暂时无法连接服务，请稍后重试。'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <form class="login-card panel" @submit.prevent="submit">
    <h1>知枢智能服务</h1>
    <label for="username">用户名</label>
    <input id="username" v-model="username" autocomplete="username" required :disabled="busy" />
    <label for="password">密码</label>
    <input id="password" v-model="password" type="password" autocomplete="current-password" required :disabled="busy" />
    <p v-if="errorMessage || loginNotice" class="error" role="alert">{{ errorMessage || loginNotice }}</p>
    <button class="primary" :disabled="busy">{{ busy ? '正在登录…' : '登录' }}</button>
  </form>
</template>
