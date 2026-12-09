<script setup lang="ts">
import type { IconPack, Resource } from './api'
import { lower, quantity, resourceIcon, resourceName } from './display'

defineProps<{ items: Resource[]; showChance?: boolean; iconPack: IconPack }>()
</script>

<template>
  <div v-for="(resource, i) in items" :key="i" class="ingredient">
    <span class="resource-icon" aria-hidden="true">
      <img v-if="resourceIcon(resource, iconPack)" :src="resourceIcon(resource, iconPack)" alt="" loading="lazy" decoding="async">
      <span v-else>{{ lower(resource.type ?? resource.kind) === 'fluid' ? '◈' : '▫' }}</span>
    </span>
    <span :title="resourceName(resource)">{{ resourceName(resource) }}</span>
    <strong class="number">{{ quantity(resource.quantity ?? resource.amount) }} {{ resource.unit }}</strong>
    <small v-if="showChance && resource.chance != null && resource.chance < 10_000" class="muted">
      {{ (resource.chance / 100).toLocaleString('zh-CN') }}%
    </small>
  </div>
</template>
