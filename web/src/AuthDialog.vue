<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { message, request, type User } from './api'
import UiIcon from './components/UiIcon.vue'

const props = defineProps<{ notice?: string }>()
const emit = defineEmits<{ close: []; signedIn: [user: User] }>()
const dialog = ref<HTMLDialogElement>()
type Mode = 'login' | 'register' | 'reset'
const mode = ref<Mode>('login')
const titles: Record<Mode, string> = { login: '登录监控账号', register: '注册监控账号', reset: '重置密码' }
const username = ref('')
const password = ref('')
const code = ref('')
const busy = ref(false)
const failure = ref('')
const feedback = ref(props.notice ?? '')
const title = computed(() => titles[mode.value])

onMounted(() => dialog.value?.showModal())

function switchMode(next: Mode) {
  mode.value = next
  password.value = ''
  code.value = ''
  failure.value = ''
  feedback.value = ''
}

async function submit() {
  if (busy.value) return
  busy.value = true
  failure.value = ''
  feedback.value = ''
  try {
    const credentials = { username: username.value.trim(), password: password.value }
    if (mode.value === 'reset') {
      await request('/auth/password/reset', 'POST', undefined, { ...credentials, code: code.value.trim() })
      switchMode('login')
      feedback.value = '密码已重置，请用新密码登录。'
    } else {
      await request('/auth/' + mode.value, 'POST', undefined, credentials)
      emit('signedIn', await request<User>('/auth/me'))
    }
  } catch (ex) { failure.value = message(ex) }
  finally { busy.value = false }
}

function cancel(event: Event) {
  if (busy.value) event.preventDefault()
}
</script>

<template>
  <dialog ref="dialog" class="login-panel" aria-labelledby="login-title" @cancel="cancel" @close="$emit('close')">
    <div class="login-header">
      <div class="login-brand">
        <span class="brand-mark" aria-hidden="true">
          <UiIcon name="brand" :size="17" />
        </span>
        <h2 id="login-title">{{ title }}</h2>
      </div>
      <button class="small quiet" type="button" :disabled="busy" aria-label="关闭" @click="dialog?.close()">
        <UiIcon name="close" :size="15" />
      </button>
    </div>

    <p v-if="mode === 'reset'" class="muted" style="font-size: 12.5px">请向服务器管理员索取一次性重置码。</p>

    <form class="form-stack" @submit.prevent="submit">
      <label>用户名
        <input
          v-model.trim="username"
          name="username"
          autocomplete="username"
          autocapitalize="none"
          pattern="[a-zA-Z0-9_\-]{3,32}"
          minlength="3"
          maxlength="32"
          required
          autofocus
          title="3–32 位字母、数字、下划线或连字符"
        >
      </label>
      <label v-if="mode === 'reset'">重置码
        <input v-model.trim="code" name="code" autocomplete="one-time-code" required>
      </label>
      <label>{{ mode === 'reset' ? '新密码' : '密码' }}
        <input
          v-model="password"
          name="password"
          type="password"
          :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
          :minlength="mode === 'login' ? undefined : 8"
          maxlength="128"
          required
        >
      </label>
      <p v-if="mode !== 'login'" class="muted" style="font-size: 12px">使用 8–128 个字符的密码。</p>
      <p v-if="failure" class="warning" role="alert">{{ failure }}</p>
      <p v-if="feedback" class="save-hint" role="status">{{ feedback }}</p>

      <div class="action-row" style="padding-top: 4px">
        <button type="submit" class="primary" :disabled="busy">
          {{ mode === 'reset' ? '重置密码' : mode === 'register' ? '注册' : '登录' }}
        </button>
        <template v-if="mode === 'login'">
          <button type="button" :disabled="busy" class="quiet" @click="switchMode('register')">注册</button>
          <button type="button" :disabled="busy" class="quiet" @click="switchMode('reset')">忘记密码</button>
        </template>
        <button v-else type="button" :disabled="busy" class="quiet" @click="switchMode('login')">返回登录</button>
      </div>
    </form>
  </dialog>
</template>
