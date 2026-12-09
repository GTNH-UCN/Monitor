<script setup lang="ts">
import { computed, ref } from 'vue'
import type { Machine } from './api'
import { faultKindOptions, faultName, machineName, shortTime } from './display'

export type Silence = { id: number; machineId?: string | null; kind?: string | null; until?: number; untilAt?: number }
const props = defineProps<{ silences: Silence[]; machines: Machine[]; signedIn: boolean; now: number; pending: boolean }>()
const emit = defineEmits<{
  create: [data: { machineId: string | null; kind: string | null; until: number }]
  remove: [id: number]
  login: []
}>()
const machineId = ref('')
const kind = ref('')
const minutes = ref(30)
const machineNames = computed(() => new Map(props.machines.map(machine => [machine.machineId, machineName(machine)])))
const orderedMachines = computed(() => [...machineNames.value].sort((a, b) => a[1].localeCompare(b[1], 'zh-CN')))
const active = computed(() => props.silences.filter(row => (row.until ?? row.untilAt ?? 0) > props.now))
const validDuration = computed(() => Number.isInteger(minutes.value) && minutes.value >= 1 && minutes.value <= 43200)

function label(value?: string | null) {
  return value ? faultName({ machineId: '', kind: value, startedAt: 0 }) : '所有故障类型'
}

function create() {
  if (!validDuration.value || !props.signedIn || props.pending) return
  if (!machineId.value && !window.confirm('为全服设置「' + label(kind.value) + '」的 QQ 推送静音？')) return
  emit('create', { machineId: machineId.value || null, kind: kind.value || null, until: Date.now() + minutes.value * 60000 })
}
</script>

<template>
  <section class="settings-layout" aria-label="静音规则">
    <div class="settings-toolbar"><h1>静音规则</h1></div>
    <article class="settings-card panel">
      <h2>生效中的规则</h2>
      <p v-if="!active.length" class="muted">当前没有生效的静音规则。</p>
      <ul v-else class="settings-list">
        <li v-for="row in active" :key="row.id">
          <strong>{{ row.machineId ? machineNames.get(row.machineId) ?? row.machineId : '全服' }} · {{ label(row.kind) }}</strong>
          <time>至 {{ shortTime(row.until ?? row.untilAt) }}</time>
          <button v-if="signedIn" class="small quiet" :disabled="pending" @click="$emit('remove', row.id)">取消静音</button>
        </li>
      </ul>
    </article>
    <article class="settings-card panel">
      <h2>添加静音</h2>
      <p class="muted">匹配的 QQ 推送暂停，网页继续显示故障。</p>
      <form v-if="signedIn" class="form-stack" @submit.prevent="create">
        <label>作用范围<select v-model="machineId"><option value="">全服</option>
          <option v-for="[id, name] in orderedMachines" :key="id" :value="id">{{ name }} · {{ id.slice(0, 8) }}</option>
        </select></label>
        <label>故障类型<select v-model="kind"><option value="">所有故障类型</option>
          <option v-for="[value, name] in faultKindOptions" :key="value" :value="value">{{ name }}</option>
        </select></label>
        <label>持续时间（分钟）<input v-model.number="minutes" type="number" required min="1" max="43200" step="1"></label>
        <div class="action-row"><button type="submit" class="primary" :disabled="!validDuration || pending">添加静音</button></div>
      </form>
      <button v-else type="button" @click="$emit('login')">登录后添加</button>
    </article>
  </section>
</template>
