<script setup>
import { computed, ref } from 'vue'
import { machineName } from '../src/display'
import Icon from '../src/components/UiIcon.vue'

const props = defineProps(['machines', 'visible', 'selected', 'groups', 'favorites', 'pending'])
const emit = defineEmits(['select', 'cancel', 'apply'])
const dialog = ref()
const group = ref('')
const newName = ref('')
const favorite = ref('')
const notes = ref('')

const visibleIds = computed(() => new Set(props.visible.map(m => m.machineId)))
const chosen = computed(() => props.machines.filter(m => props.selected.has(m.machineId)))
const outside = computed(() => chosen.value.filter(m => !visibleIds.value.has(m.machineId)).length)
const remaining = computed(() => visibleIds.value.size - chosen.value.length + outside.value)

function selectVisible() {
  emit('select', new Set([...props.selected, ...visibleIds.value]))
}

function edit() {
  group.value = newName.value = favorite.value = notes.value = ''
  dialog.value.showModal()
}

const names = computed(() => new Map(props.groups.map(g => [String(g.id), g.name])))
const groupName = computed(() => {
  if (group.value === '@none') return '未分组'
  if (group.value === '@new') return newName.value.trim()
  return names.value.get(group.value)
})
const warning = computed(() => {
  if (chosen.value.length !== props.selected.size) return '部分机器已不可用，请重新选择。'
  if (group.value === '@new' && !groupName.value) return '请填写新分组名称。'
  if (group.value === '@new' && props.groups.some(g => g.name === groupName.value)) return '已有同名分组，请直接选择。'
  if (group.value && !groupName.value) return '目标分组已不可用，请重新选择。'
  if (notes.value.trim()) {
    const tooLong = chosen.value.filter(m => {
      const previous = m.notes || m.remark || ''
      return previous.length + Number(Boolean(previous)) + notes.value.trim().length > 280
    })
    if (tooLong.length) return `追加后有 ${tooLong.length} 台机器的备注超过 280 字，请缩短内容。`
  }
  return ''
})
const preview = computed(() => chosen.value.map(m => {
  const changes = []
  const before = names.value.get(String(m.groupId)) ?? '未分组'
  if (group.value && groupName.value && before !== groupName.value) changes.push(before + ' → ' + groupName.value)
  if (favorite.value && props.favorites.has(m.machineId) !== (favorite.value === 'add')) {
    changes.push(favorite.value === 'add' ? '加入收藏' : '取消收藏')
  }
  if (notes.value.trim()) changes.push('追加备注')
  return { machine: m, changes }
}))
const changed = computed(() => preview.value.filter(item => item.changes.length).length)

function apply() {
  if (warning.value || !changed.value || props.pending) return
  const patch = { ids: chosen.value.map(m => m.machineId) }
  if (group.value === '@new') patch.newGroup = groupName.value
  else if (group.value) patch.groupId = group.value === '@none' ? null : group.value
  if (favorite.value) patch.favorite = favorite.value === 'add'
  if (notes.value.trim()) patch.notes = notes.value.trim()
  dialog.value.close()
  emit('apply', patch)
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
    <div class="actions">
      <button class="small primary batch-edit" :disabled="pending || !selected.size" @click="edit">
        <Icon name="edit" :size="13"/>{{pending ? '应用中…' : '批量编辑'}}
      </button>
      <button class="small quiet" :disabled="pending" @click="emit('cancel')">退出多选</button>
    </div>
    <dialog ref="dialog" class="batch-dialog" aria-label="批量编辑机器">
      <form @submit.prevent="apply">
        <header>
          <h2>批量编辑 · {{selected.size}} 台</h2>
          <button type="button" class="small quiet" aria-label="关闭批量编辑" @click="dialog.close()"><Icon name="close"/></button>
        </header>
        <p v-if="outside" class="accent-text">包含当前筛选外的 {{outside}} 台机器。可返回选择栏，点击“仅留匹配项”。</p>
        <div class="fields">
          <label>机器分组
            <select v-model="group" aria-label="目标分组" autofocus>
              <option value="">保持原分组</option>
              <option value="@new">＋ 新建分组</option>
              <option value="@none">移出分组</option>
              <option v-for="g in groups" :key="g.id" :value="String(g.id)">{{g.name}}</option>
            </select>
          </label>
          <label>我的收藏
            <select v-model="favorite" aria-label="收藏操作">
              <option value="">保持原状态</option>
              <option value="add">加入收藏</option>
              <option value="remove">取消收藏</option>
            </select>
          </label>
        </div>
        <label v-if="group==='@new'">新分组名称
          <input v-model="newName" maxlength="48" aria-label="新分组名称" placeholder="例如：钛冶炼线">
        </label>
        <label>追加备注
          <textarea v-model="notes" rows="2" maxlength="280" aria-label="追加备注" placeholder="留空不修改，填写后追加到原备注下一行"/>
        </label>
        <strong>变更预览 · {{changed}} 台有改动</strong>
        <ul class="preview">
          <li v-for="{machine,changes} in preview" :key="machine.machineId">
            <span>{{machineName(machine)}} <small v-if="!visibleIds.has(machine.machineId)" class="accent-text">筛选外</small></span>
            <span class="muted">{{changes.join(' · ') || '无改动'}}</span>
          </li>
        </ul>
        <p v-if="warning" class="fault-text" role="alert">{{warning}}</p>
        <footer>
          <button type="button" class="quiet" @click="dialog.close()">取消</button>
          <button type="submit" class="primary batch-apply" :disabled="pending || !!warning || !changed">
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
li span:last-child {text-align:right}
footer {justify-content:flex-end}
@media(max-width:420px) {
  .batch-dialog {padding:12px}
  .batch-bar {gap:3px;padding:5px 7px}
  .batch-bar .small {padding-inline:6px}
}
</style>
