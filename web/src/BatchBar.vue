<script setup lang="ts">
import { useRowWindow } from './useRowWindow'
import type { Machine, Group } from './api'
import { computed, nextTick, ref, shallowRef } from 'vue'
import { coordinates, dimensionName, machineName } from './display'
import Icon from './components/UiIcon.vue'

export interface BatchPatch {
  ids: string[]
  groupId?: string | null
  newGroup?: string
  expectedGroupIds?: (string | null)[]
  favorite?: boolean
  expectedFavorites?: boolean[]
  notes?: string
  expectedNotes?: string
}

const props = defineProps<{
  machines: Machine[]
  visible: Machine[]
  selected: Set<string>
  groups: Group[]
  favorites: Set<string>
  pending: boolean
  error?: string
}>()
const emit = defineEmits<{ select: [ids: Set<string>]; cancel: []; apply: [patch: BatchPatch] }>()
const dialog = ref<HTMLDialogElement>()
const submitted = ref(false)
const opened = shallowRef<Map<string, { group: string | null; favorite: boolean; notes: string }>>()
const limit = 1000
const group = ref('')
const newName = ref('')
const favorite = ref('')
const notes = ref('')

const visibleIds = computed(() => new Set(props.visible.filter(m => m.availability !== 'REMOVED').map(m => m.machineId)))
const chosen = computed(() => props.machines.filter(m => props.selected.has(m.machineId)))
const outside = computed(() => [...props.selected].filter(id => !visibleIds.value.has(id)).length)
const remaining = computed(() => visibleIds.value.size - props.selected.size + outside.value)

function selectVisible() {
  emit('select', new Set([...props.selected, ...visibleIds.value]))
}

async function edit() {
  group.value = newName.value = favorite.value = notes.value = ''
  review()
  await nextTick()
  dialog.value?.showModal()
}

function review() {
  submitted.value = false
  opened.value = new Map(chosen.value.map(m => [m.machineId, {
    group: m.groupId ?? null, favorite: props.favorites.has(m.machineId), notes: m.notes || m.remark || '',
  }]))
}

// 轮询只更新预览，已选操作涉及的值发生变化时需再核对一次。
const conflict = computed(() => chosen.value.find(m => {
  const before = opened.value?.get(m.machineId)
  return !before || (group.value && before.group !== (m.groupId ?? null))
    || (favorite.value && before.favorite !== props.favorites.has(m.machineId))
    || (notes.value.trim() && before.notes !== (m.notes || m.remark || ''))
}))

const names = computed(() => new Map(props.groups.map(g => [String(g.id), g.name])))
const groupName = computed(() => {
  if (group.value === '@none') return '未分组'
  if (group.value === '@new') return newName.value.trim()
  return names.value.get(group.value)
})
const warning = computed(() => {
  if (chosen.value.length !== props.selected.size || chosen.value.some(m => m.availability === 'REMOVED')) {
    return '部分机器已不可用，请重新选择。'
  }
  if (group.value === '@new' && !groupName.value) return '请填写新分组名称。'
  if (group.value === '@new' && props.groups.some(g => g.name === groupName.value)) return '已有同名分组，请直接选择。'
  if (group.value && !groupName.value) return '目标分组已不可用，请重新选择。'
  if (notes.value.trim()) {
    const tooLong = chosen.value.filter(m => {
      const previous = m.notes || m.remark || ''
      return Array.from((previous ? previous + '\n' : '') + notes.value.trim()).length > 280
    })
    if (tooLong.length) return `追加后「${machineName(tooLong[0])}」等 ${tooLong.length} 台机器的备注超过 280 字，请缩短内容。`
  }
  if (new TextEncoder().encode(JSON.stringify(patch.value)).length > 64 * 1024) {
    return '本次提交超过 64 KiB，请分批操作。'
  }
  return ''
})
const preview = computed(() => chosen.value.map(m => {
  const changes = []
  const before = names.value.get(String(m.groupId)) ?? '未分组'
  const target = group.value === '@none' ? '' : group.value
  if (group.value && groupName.value && String(m.groupId ?? '') !== target) {
    changes.push(before + ' → ' + groupName.value)
  }
  if (favorite.value && props.favorites.has(m.machineId) !== (favorite.value === 'add')) {
    changes.push(favorite.value === 'add' ? '加入收藏' : '取消收藏')
  }
  if (notes.value.trim()) changes.push('追加备注')
  return { machine: m, changes }
}))
const {list, visible: previewRows, before, after} = useRowWindow(preview, row => row.machine.machineId, 54)
const changed = computed(() => preview.value.filter(item => item.changes.length).length)

// 仅用于检测并发修改。按提交顺序对 UTF-16 码元做 FNV-1a，备注禁止 NUL。
const notesVersion = computed(() => {
  let hash = 0xcbf29ce484222325n
  for (const machine of chosen.value) {
    const value = (machine.notes || machine.remark || '') + '\0'
    for (let i = 0; i < value.length; i++) {
      hash = BigInt.asUintN(64, (hash ^ BigInt(value.charCodeAt(i))) * 0x100000001b3n)
    }
  }
  return hash.toString(16)
})

const patch = computed(() => {
  const data: BatchPatch = { ids: chosen.value.map(m => m.machineId) }
  if (group.value === '@new') data.newGroup = groupName.value
  else if (group.value) data.groupId = group.value === '@none' ? null : group.value
  if (group.value) data.expectedGroupIds = chosen.value.map(m => m.groupId ?? null)
  if (favorite.value) {
    data.favorite = favorite.value === 'add'
    data.expectedFavorites = data.ids.map(id => props.favorites.has(id))
  }
  if (notes.value.trim()) {
    data.notes = notes.value.trim()
    data.expectedNotes = notesVersion.value
  }
  return data
})

function apply() {
  if (warning.value || conflict.value || !changed.value || props.pending) return
  submitted.value = true
  emit('apply', patch.value)
}
</script>

<template>
  <div class="batch-bar">
    <strong aria-live="polite">已选 {{selected.size}} 台<span v-if="outside"> · 筛选外 {{outside}} 台</span></strong>
    <button class="small batch-select-all" :disabled="pending || !remaining" @click="selectVisible">
      全选匹配项 ({{visibleIds.size}})
    </button>
    <button v-if="outside" class="small" :disabled="pending"
      @click="emit('select', new Set([...selected].filter(id => visibleIds.has(id))))">仅留匹配项</button>
    <button class="small quiet" :disabled="pending || !selected.size" @click="emit('select',new Set())">清空</button>
    <span v-if="selected.size > limit" class="fault-text" role="alert">每次最多修改 {{limit}} 台机器，请分批操作。</span>
    <div class="actions">
      <button class="small primary batch-edit" :disabled="pending || !selected.size || selected.size > limit" @click="edit">
        <Icon name="edit" :size="13"/>{{pending ? '应用中…' : '批量编辑'}}
      </button>
      <button class="small quiet" :disabled="pending" @click="emit('cancel')">退出多选</button>
    </div>
    <dialog @cancel="pending && $event.preventDefault()" @close="opened = undefined" ref="dialog"
      class="batch-dialog" aria-label="批量编辑机器">
      <form v-if="opened" @submit.prevent="apply">
        <header>
          <h2>批量编辑 · {{selected.size}} 台</h2>
          <button type="button" class="small quiet" aria-label="关闭批量编辑" :disabled="pending" @click="dialog?.close()"><Icon name="close"/></button>
        </header>
        <p v-if="outside" class="accent-text">包含当前筛选外的 {{outside}} 台机器。可返回选择栏，点击“仅留匹配项”。</p>
        <div class="fields">
          <label>机器分组
            <select v-model="group" :disabled="pending" aria-label="目标分组" autofocus>
              <option value="">保持原分组</option>
              <option value="@new">＋ 新建分组</option>
              <option value="@none">移出分组</option>
              <option v-for="g in groups" :key="g.id" :value="String(g.id)">{{g.name}}</option>
            </select>
          </label>
          <label>我的收藏
            <select v-model="favorite" :disabled="pending" aria-label="收藏操作">
              <option value="">保持原状态</option>
              <option value="add">加入收藏</option>
              <option value="remove">取消收藏</option>
            </select>
          </label>
        </div>
        <label v-if="group==='@new'">新分组名称
          <input v-model="newName" :disabled="pending" maxlength="64" aria-label="新分组名称" placeholder="例如：钛冶炼线">
        </label>
        <label>追加备注
          <textarea v-model="notes" :disabled="pending" rows="2" maxlength="280" aria-label="追加备注" placeholder="留空不修改，填写后追加到原备注下一行"/>
        </label>
        <strong>变更预览 · {{changed}} 台有改动</strong>
        <ul class="preview" ref="list">
          <li v-if="before" aria-hidden="true" :style="{height:before+'px',padding:0}"/>
          <li v-for="{machine,changes} in previewRows" :key="machine.machineId" :data-row="machine.machineId">
            <span>
              {{machineName(machine)}} <small v-if="!visibleIds.has(machine.machineId)" class="accent-text">筛选外</small>
              <small v-if="notes.trim()" class="location prior">原备注　{{machine.notes || machine.remark || '无'}}</small>
              <small class="location">{{dimensionName(machine.dimension)}} · {{coordinates(machine)}}</small>
            </span>
            <span class="muted">{{changes.join(' · ') || '无改动'}}</span>
          </li>
          <li v-if="after" aria-hidden="true" :style="{height:after+'px',padding:0}"/>
        </ul>
        <p v-if="warning" class="fault-text" role="alert">{{warning}}</p>
        <p v-else-if="conflict && !pending" class="fault-text" role="alert">
          「{{machineName(conflict)}}」的资料有变动，请核对最新预览。
          <button type="button" class="small" @click="review">已核对</button>
        </p>
        <p v-else-if="submitted && error" class="fault-text" role="alert">{{error}}</p>
        <footer>
          <button type="button" class="quiet" :disabled="pending" @click="dialog?.close()">取消</button>
          <button type="submit" class="primary batch-apply" :disabled="pending || !!warning || !!conflict || !changed">
            确认修改 {{changed}} 台
          </button>
        </footer>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.batch-bar, .actions, header, footer {display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.batch-bar {padding:7px 10px;font-size:12px;background:var(--active);border-bottom:1px solid var(--accent-border)}
.batch-bar>strong {color:var(--accent);margin-right:4px}
.actions {margin-left:auto}
.batch-dialog {
  color:var(--text);background:var(--panel);width:min(560px,calc(100vw - 24px));max-height:calc(100dvh - 24px);
  padding:16px;border:1px solid var(--line-strong);border-radius:var(--radius-lg);box-shadow:var(--shadow-lg);font-size:13px
}
.batch-dialog::backdrop {background:#03060bae;backdrop-filter:blur(4px)}
form, label, .fields {display:grid;grid-template-columns:minmax(0,1fr);gap:12px}
header {justify-content:space-between}
.fields {grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
label {gap:5px;color:var(--muted)}
label>* {min-width:0;color:var(--text)}
textarea {resize:vertical}
.preview {max-height:min(210px,26dvh);overflow:auto;padding:0;border-radius:var(--radius-sm);background:var(--well)}
li {display:grid;grid-template-columns:1fr 1.25fr;gap:8px;padding:8px 10px;overflow-wrap:anywhere;font-size:12px}
li+li {border-top:1px solid var(--line)}
.prior {white-space:pre-wrap}
.location {display:block;color:var(--muted)}
li span:last-child {text-align:right}
footer {justify-content:flex-end}
@media(max-width:420px) {
  .batch-dialog {padding:12px}
  .batch-bar {gap:3px;padding:5px 7px}
  .batch-bar .small {padding-inline:6px}
}
</style>
