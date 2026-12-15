<script setup lang="ts">
import FleetName from './FleetName.vue'
import { computed } from 'vue'
import type { IconPack, Machine } from '../api'
import {
  currentConsumption, dimensionName, faultKindName, lower, machineHasFault, machineName, machineState,
  progressPercent, quantity, resourceIcon, stateName,
} from '../display'
import AssetIcon from './AssetIcon.vue'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  machine: Machine
  selected: boolean
  favorite: boolean
  layout: 'grid' | 'list'
  iconPack: IconPack
  groupName?: string
  hiddenReason?: string
  distance?: number | null
}>()

defineEmits<{
  select: [id: string, event: MouseEvent]
  toggleFavorite: [id: string]
}>()

const state = computed(() => machineState(props.machine))
const hasFault = computed(() => machineHasFault(props.machine))
const alertBadge = computed(() => {
  if (!hasFault.value || !props.machine.faultKind) return ''
  return faultKindName(props.machine.faultKind)
})
const title = computed(() => machineName(props.machine))
const icon = computed(() => resourceIcon(props.machine, props.iconPack))
const progress = computed(() => lower(props.machine.availability) === 'loaded' ? progressPercent(props.machine) : null)
const energyKind = computed(() => lower(props.machine.energyKind))
const energyText = computed(() => {
  const consumption = currentConsumption(props.machine)
  if (consumption == null) return ''
  const raw = String(consumption)
  if (raw === '0') return ''
  const unit = energyKind.value === 'eu' ? 'EU/t' : energyKind.value === 'steam' ? 'mB/t' : ''
  return `${quantity(raw)} ${unit}`.trim()
})
const distanceText = computed(() => {
  if (props.distance == null || !Number.isFinite(props.distance)) return ''
  return props.distance < 10 ? `${props.distance.toFixed(1)} 格` : `${Math.round(props.distance)} 格`
})
</script>

<template>
  <article class="machine-card-wrap" :data-machine-id="machine.machineId">
    <button
      type="button"
      class="machine-card"
      :class="{ 'is-hidden-machine': !!hiddenReason, 'has-alert': hasFault && state !== 'faulted' }"
      :data-state="state"
      :aria-pressed="selected"
      :aria-label="[title, dimensionName(machine.dimension), groupName, hiddenReason, alertBadge, machine.recipeSummary, energyText, stateName(state)].filter(Boolean).join(' · ')"
      @click="$emit('select', machine.machineId, $event)"
    >
      <template v-if="layout === 'grid'">
        <div class="card-head">
          <AssetIcon :src="icon" size="lg" fallback="machine" />
          <div class="card-title-group">
            <FleetName class="card-name" :machine="machine" />
            <span class="card-sub">
              <span class="card-dim">{{ dimensionName(machine.dimension) }}</span>
              <span v-if="distanceText" class="tag-chip distance-chip">{{ distanceText }}</span>
              <span v-if="groupName" class="tag-chip">{{ groupName }}</span>
              <span v-if="hiddenReason" class="tag-chip accent">{{ hiddenReason }}</span>
              <span v-if="alertBadge" class="tag-chip fault">{{ alertBadge }}</span>
            </span>
            <span v-if="machine.recipeSummary || machine.hasRecipe" class="card-sub">
              <span class="card-recipe-pill" :title="machine.recipeSummary ?? '已捕获配方'">
                {{ machine.recipeSummary ?? '已捕获配方' }}
              </span>
            </span>
          </div>
        </div>
        <div class="card-footer">
          <span class="state-pill" :data-state="state">{{ stateName(state) }}</span>
          <div class="card-telemetry">
            <span v-if="energyText" class="card-energy" :class="energyKind" :title="energyText">{{ energyText }}</span>
            <span v-if="progress != null" class="card-progress">
              <span class="progress-track" :data-state="state" role="progressbar" :aria-valuenow="progress" aria-valuemin="0" aria-valuemax="100" :aria-label="title + '加工进度'">
                <span class="progress-fill" :style="{ width: progress + '%' }" />
              </span>
              <span class="number">{{ progress }}%</span>
            </span>
          </div>
        </div>
      </template>

      <template v-else>
        <AssetIcon :src="icon" size="md" fallback="machine" />
        <div class="card-title-group">
          <FleetName class="card-name" :machine="machine" />
          <span class="card-sub">
            <span class="card-dim">{{ dimensionName(machine.dimension) }}</span>
            <span v-if="distanceText" class="tag-chip distance-chip">{{ distanceText }}</span>
            <span v-if="groupName" class="tag-chip">{{ groupName }}</span>
            <span v-if="hiddenReason" class="tag-chip accent">{{ hiddenReason }}</span>
            <span v-if="alertBadge" class="tag-chip fault">{{ alertBadge }}</span>
          </span>
        </div>
        <div class="list-col-recipe">
          <span v-if="machine.recipeSummary || machine.hasRecipe" class="card-recipe-pill" :title="machine.recipeSummary ?? '已捕获配方'">
            {{ machine.recipeSummary ?? '已捕获配方' }}
          </span>
          <span v-if="energyText" class="card-energy" :class="energyKind">{{ energyText }}</span>
        </div>
        <div class="list-col-status">
          <span v-if="progress != null" class="card-progress">
            <span class="progress-track" :data-state="state" role="progressbar" :aria-valuenow="progress" aria-valuemin="0" aria-valuemax="100" :aria-label="title + '加工进度'">
              <span class="progress-fill" :style="{ width: progress + '%' }" />
            </span>
            <span class="number">{{ progress }}%</span>
          </span>
          <span class="state-pill" :data-state="state">{{ stateName(state) }}</span>
        </div>
      </template>
    </button>

    <button
      type="button"
      class="favorite-btn"
      :aria-label="(favorite ? '取消收藏 ' : '收藏 ') + title"
      :aria-pressed="favorite"
      :title="favorite ? '取消收藏' : '收藏'"
      @click="$emit('toggleFavorite', machine.machineId)"
    >
      <UiIcon :name="favorite ? 'star-fill' : 'star'" :size="15" />
    </button>
  </article>
</template>
