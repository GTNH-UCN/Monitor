<script setup lang="ts">
import { computed } from 'vue'
import { useRowWindow } from '../useRowWindow'
import type { Fault, User } from '../api'
import { deliveryName, deliveryReason, dimensionName, duration, faultEndLabel, faultId, faultName, lower, shortTime } from '../display'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  title: string
  faults: Fault[]
  selectedFaultId: string
  selectedFault?: Fault
  faultDetail: Fault | null
  faultDetailError: string
  faultDetailLoading: boolean
  hasLocalFilter: boolean
  activeCursor: string
  appending: boolean
  totalLoaded: number
  isHistory: boolean
  mobileDetail: boolean
  split: number
  dragging?: boolean
  now: number
  user: User | null
  hasMachine: (fault: Fault) => boolean
  machineLabel: (machineId: string, storedName?: string) => string
}>()

const {list, visible, before, after} = useRowWindow(computed(() => props.faults), faultId, 74, 6)
defineEmits<{
  choose: [id: string]
  loadMore: []
  closeMobile: []
  retryDetail: [id: string]
  openMachine: [machineId: string]
  openSettings: []
  ack: [id: string]
  silence: [fault: Fault]
  startResize: [event: PointerEvent]
}>()

function deliveryClass(status: string) {
  const s = lower(status)
  if (s === 'sent') return 'good'
  if (s === 'rejected' || s === 'target_unavailable' || s === 'expired') return 'fault'
  if (s === 'pending' || s === 'sending' || s === 'retry' || s === 'collecting') return 'accent'
  return ''
}
function maintenanceDetail(fault: Fault) {
  const reason = fault.gtReason?.trim()
  if (!reason) return ''
  return reason.startsWith('缺 ') || reason.startsWith('需维护') ? reason : ''
}
</script>

<template>
  <div class="pane-split" :class="{ 'show-mobile-detail': mobileDetail }" :style="{ '--list-size': split + '%' }">
    <section class="list-pane panel" aria-label="故障列表">
      <div class="pane-heading">
        <div class="pane-heading-title">
          <h1>{{ title }}</h1>
          <span class="count-chip">{{ faults.length }} 条</span>
        </div>
      </div>

      <div v-if="!faults.length" class="empty">
        <UiIcon name="check" :size="24" />
        <p>此处没有符合条件的故障记录。</p>
      </div>

      <div v-else ref="list" class="fault-list-body">
        <div v-if="before" aria-hidden="true" :style="{height: before+'px'}"/>
        <button
          v-for="fault in visible" :data-row="faultId(fault)"
          :key="faultId(fault)"
          type="button"
          class="fault-row"
          :class="{ resolved: !!fault.endedAt }"
          :aria-pressed="selectedFaultId === faultId(fault)"
          @click="$emit('choose', faultId(fault))"
        >
          <span class="fault-symbol" aria-hidden="true">
            <UiIcon :name="fault.endedAt ? 'check' : 'alert'" :size="16" />
          </span>
          <span class="fault-row-info">
            <strong>{{ faultName(fault) }}</strong>
            <small>
              {{ machineLabel(fault.machineId, fault.machineName ?? fault.name) }}
              <template v-if="fault.dimension != null"> · {{ dimensionName(fault.dimension) }} ({{ fault.x }}, {{ fault.y }}, {{ fault.z }})</template>
            </small>
            <span v-if="fault.acknowledgedAt || fault.silenced || maintenanceDetail(fault)" class="fault-row-tags">
              <span v-if="maintenanceDetail(fault)" class="tag-chip fault">{{ maintenanceDetail(fault) }}</span>
              <span v-if="fault.acknowledgedAt" class="tag-chip good">已确认</span>
              <span v-if="fault.silenced" class="tag-chip accent">已静音</span>
            </span>
          </span>
          <span class="fault-row-right">
            <time>{{ fault.baseline ? '首次观测 ' : '' }}{{ shortTime(fault.startedAt) }}</time>
            <span class="subtle number" style="font-size: 11px">{{ duration((fault.endedAt ?? now) - fault.startedAt) }}</span>
          </span>
        </button>
        <div v-if="after" aria-hidden="true" :style="{height: after+'px'}"/>
      </div>

      <p v-if="hasLocalFilter && activeCursor" class="empty" style="padding: 12px">筛选仅匹配已载入记录。</p>
      <button v-if="activeCursor && totalLoaded < 2500" type="button" class="load-more subtle-btn" :disabled="appending" @click="$emit('loadMore')">
        {{ appending ? '正在加载更多…' : '加载更多' }}
      </button>
      <p v-else-if="activeCursor" class="empty" style="padding: 14px">
        已显示最近 2500 条，{{ isHistory ? '请缩小查询时间范围。' : '可按分组缩小查询范围。' }}
      </p>
    </section>

    <div class="split-handle" :class="{ dragging }" role="separator" aria-orientation="vertical" aria-label="调整列表与详情宽度" @pointerdown="$emit('startResize', $event)" />

    <section class="detail-pane panel" aria-label="故障详情">
      <button type="button" class="mobile-back quiet small" @click="$emit('closeMobile')">‹ 返回故障列表</button>

      <article v-if="selectedFault" class="detail-content">
        <div class="detail-hero">
          <span
            class="fault-symbol"
            :class="{ resolved: !!selectedFault.endedAt }"
            style="width: 44px; height: 44px; border-radius: 10px"
            aria-hidden="true"
          >
            <UiIcon :name="selectedFault.endedAt ? 'check' : 'alert'" :size="22" />
          </span>
          <div class="detail-hero-info">
            <div class="detail-hero-top">
              <h2>{{ faultName(selectedFault) }}</h2>
              <span
                class="state-pill"
                :data-state="selectedFault.endedAt ? 'running' : lower(selectedFault.availability) === 'unloaded' ? 'unloaded' : 'faulted'"
              >
                {{ faultEndLabel(selectedFault) || (lower(selectedFault.availability) === 'unloaded' ? '等待重新观测' : '未恢复') }}
              </span>
            </div>
            <div class="detail-subtitle">
              <span>{{ machineLabel(selectedFault.machineId, selectedFault.machineName ?? selectedFault.name) }}</span>
              <span v-if="selectedFault.acknowledgedAt" class="tag-chip good">已确认</span>
              <span v-if="selectedFault.silenced" class="tag-chip accent">已静音</span>
            </div>
          </div>
        </div>

        <dl class="fault-attributes">
          <div>
            <dt>机器</dt>
            <dd>{{ machineLabel(selectedFault.machineId, selectedFault.machineName ?? selectedFault.name) }}</dd>
          </div>
          <div v-if="selectedFault.dimension != null">
            <dt>坐标</dt>
            <dd class="mono">{{ dimensionName(selectedFault.dimension) }} · {{ selectedFault.x }}, {{ selectedFault.y }}, {{ selectedFault.z }}</dd>
          </div>
          <div :class="{ 'span-2': selectedFault.baseline }">
            <dt>发生时间</dt>
            <dd>{{ selectedFault.baseline ? '首次观测前已发生，具体时间未知' : shortTime(selectedFault.startedAt) }}</dd>
          </div>
          <div v-if="selectedFault.baseline">
            <dt>首次观测</dt>
            <dd class="mono">{{ shortTime(selectedFault.startedAt) }}</dd>
          </div>
          <div>
            <dt>{{ selectedFault.baseline || !selectedFault.endedAt && lower(selectedFault.availability) !== 'loaded' ? '自首次观测经过' : '持续' }}</dt>
            <dd class="mono">{{ duration((selectedFault.endedAt ?? now) - selectedFault.startedAt) }}</dd>
          </div>
          <div>
            <dt>原始原因</dt>
            <dd><code>{{ selectedFault.gtReason ?? '—' }}</code></dd>
          </div>
          <div>
            <dt>确认</dt>
            <dd class="mono">{{ shortTime(selectedFault.acknowledgedAt) }}</dd>
          </div>
          <div v-if="user?.role === 'admin' && faultDetail && !selectedFault.deliveries?.length" class="span-2">
            <dt>通知</dt>
            <dd class="fault-notice-row">
              <span>{{ selectedFault.notification ?? '暂无投递记录' }}</span>
              <button
                v-if="selectedFault.notification?.includes('停用')"
                type="button"
                class="small subtle-btn"
                @click="$emit('openSettings')"
              >
                前往设置开启
              </button>
            </dd>
          </div>
        </dl>

        <div v-if="faultDetailError" class="warning" role="alert">
          <p>故障详情读取失败：{{ faultDetailError }}。<template v-if="user?.role === 'admin'">QQ 投递结果暂不可用。</template></p>
          <div class="action-row" style="margin-top: 8px">
            <button type="button" class="small subtle-btn" :disabled="faultDetailLoading" @click="$emit('retryDetail', selectedFaultId)">
              重试故障详情
            </button>
          </div>
        </div>
        <p v-else-if="faultDetailLoading && !faultDetail" class="muted" role="status">正在读取故障详情…</p>

        <section v-if="user?.role === 'admin' && faultDetail && selectedFault.deliveries?.length" class="detail-section">
          <h3>QQ 投递记录</h3>
          <ul class="history-list">
            <li v-for="delivery in selectedFault.deliveries" :key="delivery.id">
              <span>{{ delivery.target }} · {{ lower(delivery.kind) === 'recovery' ? '恢复' : '故障' }}</span>
              <span class="tag-chip" :class="deliveryClass(delivery.status)" :title="delivery.platformCode ?? ''">
                {{ deliveryName(delivery.status) }}<template v-if="delivery.platformCode && lower(delivery.status) !== 'sent'"> · {{ deliveryReason(delivery.platformCode) }}</template>
              </span>
              <time v-if="delivery.attemptedAt != null">{{ shortTime(delivery.attemptedAt) }}</time>
            </li>
          </ul>
        </section>

        <div class="action-row" style="padding-top: 4px">
          <button v-if="hasMachine(selectedFault)" type="button" class="subtle-btn" @click="$emit('openMachine', selectedFault.machineId)">
            <UiIcon name="cpu" :size="14" />
            查看机器
          </button>
          <span v-else class="tag-chip">暂无可查看的机器快照</span>
          <button
            v-if="!selectedFault.acknowledgedAt"
            type="button"
            class="primary"
            @click="$emit('ack', faultId(selectedFault))"
          >
            <UiIcon name="check" :size="14" />
            确认故障
          </button>
          <button
            v-if="!selectedFault.endedAt && !selectedFault.silenced"
            type="button"
            class="subtle-btn"
            @click="$emit('silence', selectedFault)"
          >
            <UiIcon name="bell-off" :size="14" />
            静音 30 分钟
          </button>
        </div>
      </article>

      <div v-else class="empty">
        <UiIcon name="alert" :size="24" />
        <p>选择一条记录查看故障详情。</p>
      </div>
    </section>
  </div>
</template>
