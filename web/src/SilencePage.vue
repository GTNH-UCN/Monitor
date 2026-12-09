<script setup lang="ts">
import { computed, ref } from 'vue'
import type { Machine } from './api'
import { duration, faultKindOptions, faultName, lower, machineName, machineOptionLabel, shortTime } from './display'
import UiIcon from './components/UiIcon.vue'

export type Silence = { id: number; machineId?: string | null; kind?: string | null; until?: number; untilAt?: number }

const props = defineProps<{ silences: Silence[]; machines: Machine[]; signedIn: boolean; canWrite: boolean; now: number; pending: boolean }>()
const emit = defineEmits<{
  create: [data: { machineId: string | null; kind: string | null; until: number }]
  remove: [id: number]
  login: []
  bind: []
}>()

const durationPresets = [
  { label: '15 分钟', value: 15 },
  { label: '30 分钟', value: 30 },
  { label: '1 小时', value: 60 },
  { label: '6 小时', value: 360 },
  { label: '24 小时', value: 1440 },
]

const machineId = ref('')
const kind = ref('')
const minutes = ref(30)

const machineLabels = computed(() => new Map(props.machines.map(machine => [machine.machineId, machineOptionLabel(machine)])))
const orderedMachines = computed(() =>
  props.machines
    .filter(m => lower(m.availability) !== 'removed')
    .sort((a, b) => machineName(a).localeCompare(machineName(b), 'zh-CN'))
    .map(m => [m.machineId, machineOptionLabel(m)] as const),
)
const active = computed(() => props.silences.filter(row => (row.until ?? row.untilAt ?? 0) > props.now))
const validDuration = computed(() => Number.isInteger(minutes.value) && minutes.value >= 1 && minutes.value <= 43200)

function label(value?: string | null) {
  return value ? faultName({ machineId: '', kind: value, startedAt: 0 }) : '所有故障类型'
}

function create() {
  if (!validDuration.value || !props.canWrite || props.pending) return
  if (!machineId.value && !window.confirm('为全服设置「' + label(kind.value) + '」的 QQ 推送静音？')) return
  emit('create', { machineId: machineId.value || null, kind: kind.value || null, until: Date.now() + minutes.value * 60000 })
}
</script>

<template>
  <section class="settings-page" aria-label="静音规则">
    <div class="page-header">
      <div>
        <h1>静音规则</h1>
        <p class="page-header-sub">静音仅暂停匹配的 QQ 告警推送，网页端仍实时保留故障记录。</p>
      </div>
      <span class="count-chip">{{ active.length }} 条生效中</span>
    </div>

    <div class="two-col-page">
      <article class="panel">
        <div class="pane-heading">
          <div class="pane-heading-title">
            <UiIcon name="bell-off" :size="15" />
            <h2>生效中的规则</h2>
          </div>
        </div>

        <div v-if="!active.length" class="empty">
          <UiIcon name="bell-off" :size="26" />
          <p>当前没有生效的静音规则。</p>
          <span class="empty-sub">可在右侧为单台机器或全服特定故障类型创建临时静音。</span>
        </div>

        <ul v-else class="silence-cards">
          <li v-for="row in active" :key="row.id" class="silence-item">
            <div class="silence-info">
              <div class="silence-title">
                <span class="tag-chip" :class="row.machineId ? '' : 'fault'">{{ row.machineId ? '单机' : '全服' }}</span>
                <strong>{{ row.machineId ? machineLabels.get(row.machineId) ?? row.machineId : '全服' }} · {{ label(row.kind) }}</strong>
              </div>
              <div class="silence-time">
                <span class="tag-chip accent">
                  <UiIcon name="clock" :size="11" />
                  剩余 {{ duration((row.until ?? row.untilAt ?? 0) - now) }}
                </span>
                <time>至 {{ shortTime(row.until ?? row.untilAt) }}</time>
              </div>
            </div>
            <button
              v-if="canWrite"
              type="button"
              class="small danger-quiet"
              :disabled="pending"
              @click="$emit('remove', row.id)"
            >
              取消静音
            </button>
          </li>
        </ul>
      </article>

      <article class="settings-card panel">
        <div class="settings-card-head">
          <div class="settings-card-title">
            <UiIcon name="plus" :size="15" />
            <h2>添加静音</h2>
          </div>
        </div>
        <p class="muted" style="font-size: 12.5px">匹配的 QQ 推送暂停，网页继续显示故障。</p>

        <form v-if="canWrite" class="form-stack" @submit.prevent="create">
          <label>作用范围
            <select v-model="machineId">
              <option value="">全服</option>
              <option v-for="[id, name] in orderedMachines" :key="id" :value="id">{{ name }}</option>
            </select>
          </label>
          <label>故障类型
            <select v-model="kind">
              <option value="">所有故障类型</option>
              <option v-for="[value, name] in faultKindOptions" :key="value" :value="value">{{ name }}</option>
            </select>
          </label>
          <label>持续时间（分钟）
            <input v-model.number="minutes" type="number" required min="1" max="43200" step="1">
          </label>
          <div class="preset-chips" aria-label="快捷时长">
            <button
              v-for="preset in durationPresets"
              :key="preset.value"
              type="button"
              class="small"
              :aria-pressed="minutes === preset.value"
              @click="minutes = preset.value"
            >
              {{ preset.label }}
            </button>
          </div>
          <div class="action-row" style="padding-top: 4px">
            <button type="submit" class="primary" :disabled="!validDuration || pending">添加静音</button>
          </div>
        </form>
        <div v-else-if="signedIn" class="action-row">
          <button type="button" class="primary" @click="$emit('bind')">完成游戏账号与 QQ 绑定后添加</button>
        </div>
        <div v-else class="action-row">
          <button type="button" class="primary" @click="$emit('login')">登录后添加</button>
        </div>
      </article>
    </div>
  </section>
</template>
