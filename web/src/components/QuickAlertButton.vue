<script setup lang="ts">
import { ref } from 'vue'
import { message, type AlertRule, type AlertRuleType, type QuickAlertRequest } from '../api'
import { alertRuleTypeOptions } from '../display'
import SplitActionButton from './SplitActionButton.vue'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  machineId: string
  createRule: (data: QuickAlertRequest) => Promise<AlertRule | null>
}>()
const emit = defineEmits<{ feedback: [text: string, error?: boolean]; customize: [] }>()

const control = ref<InstanceType<typeof SplitActionButton>>()
const view = ref<'conditions' | 'threshold'>('conditions')
const threshold = ref<number | ''>(100)
const pending = ref(false)

async function create(ruleType: AlertRuleType, energyThreshold?: number) {
  if (pending.value) return
  // 先归还弹层焦点，再在请求期间阻止重复提交。
  control.value?.close(true)
  emit('feedback', '')
  pending.value = true
  try {
    const created = await props.createRule({ machineId: props.machineId, ruleType, threshold: energyThreshold })
    if (created) {
      const condition = alertRuleTypeOptions.find(option => option.value === ruleType)?.label
      emit('feedback', `已设置「${condition}」一次性提醒。`)
    }
  } catch (error) {
    emit('feedback', message(error), true)
  } finally {
    pending.value = false
  }
}

function show(next: 'conditions' | 'threshold') {
  view.value = next
  void control.value?.focusPanel(next === 'threshold' ? 'input' : 'button')
}

function customize() {
  control.value?.close(true)
  emit('customize')
}

function choose(ruleType: AlertRuleType) {
  if (ruleType === 'LOW_ENERGY_DRAW') {
    threshold.value = 100
    void show('threshold')
  } else void create(ruleType)
}

function createLowEnergyAlert() {
  if (typeof threshold.value !== 'number' || !Number.isInteger(threshold.value)
    || threshold.value < 1 || threshold.value > 1_000_000_000) return
  void create('LOW_ENERGY_DRAW', threshold.value)
}
</script>

<template>
  <SplitActionButton
    ref="control"
    label="创建停止运行提醒"
    menu-label="选择提醒触发条件"
    group-label="一次性提醒"
    :panel-label="view === 'conditions' ? '触发条件' : '耗能过低提醒'"
    :menu-width="205"
    :busy="pending"
    :menu-disabled="pending"
    @action="create('STOPPED_RUNNING')"
    @open="view = 'conditions'"
  >
    <template #primary>
      <UiIcon :name="pending ? 'refresh' : 'bell'" :size="14" :spin="pending" />
    </template>
    <template v-if="view === 'conditions'">
      <button v-for="option in alertRuleTypeOptions" :key="option.value" type="button" class="small quiet split-action-option" @click="choose(option.value)">
        {{ option.label }}
      </button>
      <button type="button" class="small quiet split-action-option custom-rule-option" @click="customize">自定义</button>
    </template>
    <form v-else class="form-stack threshold-form" @submit.prevent="createLowEnergyAlert">
      <label>耗能下限（EU/t 或 mB/t）
        <input v-model.number="threshold" type="number" min="1" max="1000000000" step="1" required>
      </label>
      <div class="action-row">
        <button type="button" class="small quiet" @click="show('conditions')">返回</button>
        <button type="submit" class="small primary">创建提醒</button>
      </div>
    </form>
  </SplitActionButton>
</template>

<style scoped>
.threshold-form {
  padding: 5px;
}

.threshold-form .action-row {
  justify-content: flex-end;
}

.custom-rule-option {
  margin-block-start: 3px;
  border-block-start: 1px solid var(--line);
}
</style>
