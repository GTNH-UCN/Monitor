<script setup lang="ts">
import type { IconPack, Resource } from './api'
import { lower, quantity, resourceIcon, resourceName } from './display'
import AssetIcon from './components/AssetIcon.vue'

defineProps<{ items: Resource[]; showChance?: boolean; iconPack: IconPack }>()
</script>

<template>
  <div v-for="(resource, i) in items" :key="i" class="ingredient">
    <AssetIcon
      :src="resourceIcon(resource, iconPack)"
      size="sm"
      :fallback="lower(resource.type ?? resource.kind) === 'fluid' ? 'fluid' : 'item'"
    />
    <span class="ingredient-name" :title="resourceName(resource)">{{ resourceName(resource) }}</span>
    <span class="ingredient-qty">
      <strong class="number">{{ quantity(resource.quantity ?? resource.amount) }} {{ resource.unit }}</strong>
      <small v-if="showChance && resource.chance != null && resource.chance < 10_000" class="number">
        {{ (resource.chance / 100).toLocaleString('zh-CN') }}%
      </small>
    </span>
  </div>
</template>
