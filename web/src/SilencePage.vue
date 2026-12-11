<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { Machine } from './api'
import {
  coordinates, dimensionName, duration, faultKindOptions, faultName, lower,
  machineModelKey, machineName, machineOptionLabel, shortTime,
} from './display'
import SearchableSelect, { type SelectOption } from './components/SearchableSelect.vue'
import UiIcon from './components/UiIcon.vue'

export type Silence = { id: number; machineId?: string | null; kind?: string | null; until?: number; untilAt?: number }

const props = defineProps<{ silences: Silence[]; machines: Machine[]; signedIn: boolean; canWrite: boolean; now: number; pending: boolean; resetToken?: number }>()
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

const scopeOptions = computed<SelectOption[]>(() => [
  { value: '', label: '全服（所有机器）', sublabel: '对全服匹配故障暂停通知推送', badge: '全服' },
  ...props.machines
    .filter(m => lower(m.availability) !== 'removed')
    .sort((a, b) => machineName(a).localeCompare(machineName(b), 'zh-CN'))
    .map(m => ({
      value: m.machineId,
      label: machineName(m),
      sublabel: `${dimensionName(m.dimension)} · ${coordinates(m)}`,
      badge: m.metaId != null ? `GT #${m.metaId}` : undefined,
      searchText: `${machineName(m)} ${m.alias ?? ''} ${m.display?.name ?? ''} ${m.name} ${dimensionName(m.dimension)} ${coordinates(m)} ${machineModelKey(m)}`,
    })),
])

const kindOptions = computed<SelectOption[]>(() => [
  { value: '', label: '所有触发类型', sublabel: '包含内置 GT 故障与通知规则' },
  ...faultKindOptions.map(([value, name]) => ({ value, label: name, searchText: `${name} ${value}` })),
])

const active = computed(() => props.silences.filter(row => (row.until ?? row.untilAt ?? 0) > props.now))
const validDuration = computed(() => Number.isInteger(minutes.value) && minutes.value >= 1 && minutes.value <= 43200)

function label(value?: string | null) {
  return value ? faultName({ machineId: '', kind: value, startedAt: 0 }) : '所有故障类型'
}

watch(() => props.resetToken, (next, prev) => {
  if (next != null && next !== prev) {
    machineId.value = ''
    kind.value = ''
    minutes.value = 30
  }
})

function create() {
  if (!validDuration.value || !props.canWrite || props.pending) return
  if (!machineId.value && !window.confirm('为全服设置「' + label(kind.value) + '」的通知静音？')) return
  emit('create', { machineId: machineId.value || null, kind: kind.value || null, until: Date.now() + minutes.value * 60000 })
}

function removeSilence(row: Silence) {
  if (props.pending) return
  const target = row.machineId ? (machineLabels.value.get(row.machineId) ?? row.machineId.slice(0, 8)) : '全服'
  if (!window.confirm(`确定取消「${target} · ${label(row.kind)}」的静音规则？`)) return
  emit('remove', row.id)
}
</script>

<template>
  <section class="settings-page" aria-label="静音规则">
    <div class="page-header">
      <div>
        <h1>静音规则</h1>
        <p class="page-header-sub">静音仅暂停匹配的 QQ 与游戏内告警推送，网页端仍实时保留故障记录。</p>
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
                <strong>{{ row.machineId ? machineLabels.get(row.machineId) ?? ('已清理机器 ' + row.machineId.slice(0, 8)) : '全服' }} · {{ label(row.kind) }}</strong>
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
              @click="removeSilence(row)"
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
        <p class="muted" style="font-size: 12.5px">匹配的 QQ 与游戏内通知暂停，网页继续显示故障。</p>

        <form v-if="canWrite" class="form-stack" @submit.prevent="create">
          <div class="form-field">
            <span class="form-field-label">作用范围</span>
            <SearchableSelect
              v-model="machineId"
              :options="scopeOptions"
              aria-label="作用范围"
              placeholder="全服（所有机器）"
              search-placeholder="搜索全服、机器名称、拼音或坐标…"
              empty-text="未找到匹配的机器"
            />
          </div>
          <div class="form-field">
            <span class="form-field-label">故障类型</span>
            <SearchableSelect
              v-model="kind"
              :options="kindOptions"
              aria-label="静音故障类型"
              placeholder="所有故障类型"
              search-placeholder="搜索故障类型或拼音…"
              empty-text="未找到匹配的故障类型"
            />
          </div>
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
