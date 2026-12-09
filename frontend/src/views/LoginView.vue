<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '@/api'
import { defaultPath, login, loginNotice, logoutState, session } from '@/auth'
import { describeError } from '@/lib/errors'
import { utf8ByteLength } from '@/lib/format'

const router = useRouter()
const route = useRoute()
const username = ref('')
const password = ref('')
const errorMessage = ref('')
const issues = ref<{ username?: string; password?: string }>({})
const busy = ref(false)
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

const disabled = computed(() => busy.value || logoutState.value !== 'idle')

/** 只接受站内相对路径；具体页面是否可访问由路由守卫按角色判断。 */
function destination(): string | undefined {
  const next = route.query.next
  if (typeof next === 'string' && next.startsWith('/') && !next.startsWith('//') && !next.includes('\\')) {
    return next
  }
  return defaultPath()
}

function validate(): boolean {
  const found: { username?: string; password?: string } = {}
  if (!username.value.trim()) found.username = '请填写用户名。'
  if (!password.value) found.password = '请填写密码。'
  else if (utf8ByteLength(password.value) > 72) found.password = '密码不能超过 72 个 UTF-8 字节。'
  issues.value = found
  return Object.keys(found).length === 0
}

// 另一个标签页完成登录时，本页跟随进入对应入口。
watch([session, busy], ([active, submitting]) => {
  const target = destination()
  if (active && !submitting && target && route.path === '/login') void router.replace(target)
})

async function submit() {
  if (disabled.value || controller.signal.aborted) return
  if (!validate()) return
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
    errorMessage.value = describeError(error, '暂时无法连接服务，请稍后重试。')
    if (error instanceof ApiError && error.status === 401) password.value = ''
  } finally {
    if (!controller.signal.aborted) busy.value = false
  }
}
</script>

<template>
  <form class="login-card panel" novalidate @submit.prevent="submit">
    <div class="login-card__brand">
      <span class="brand__mark" aria-hidden="true"></span>
      <h1>知枢智能服务</h1>
      <p class="muted">登录后按账号角色进入对应工作区。</p>
    </div>

    <div class="field">
      <label for="username">用户名</label>
      <input id="username" v-model="username" name="username" autocomplete="username" required
        :disabled="disabled" :aria-invalid="!!issues.username" aria-describedby="username-issue" />
      <p v-if="issues.username" id="username-issue" class="field__error" role="alert">{{ issues.username }}</p>
    </div>

    <div class="field">
      <label for="password">密码</label>
      <input id="password" v-model="password" name="password" type="password" autocomplete="current-password"
        required :disabled="disabled" :aria-invalid="!!issues.password" aria-describedby="password-issue" />
      <p v-if="issues.password" id="password-issue" class="field__error" role="alert">{{ issues.password }}</p>
    </div>

    <p v-if="errorMessage || loginNotice" class="notice notice--error" role="alert">
      {{ errorMessage || loginNotice }}
    </p>

    <button type="submit" class="btn btn--primary btn--block" :disabled="disabled">
      {{ busy ? '正在登录…' : '登录' }}
    </button>

    <p class="login-card__hint muted">账号由管理员创建；忘记密码或需要开通请联系管理员。</p>
  </form>
</template>
