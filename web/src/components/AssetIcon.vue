<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { cachedTrim, measureIconTrim, trimStyle, type TrimTransform } from '../utils/iconTrim'
import UiIcon from './UiIcon.vue'

const props = withDefaults(defineProps<{
  src?: string
  size?: 'sm' | 'md' | 'lg' | 'xl'
  fallback?: 'machine' | 'item' | 'fluid'
  eager?: boolean
}>(), {
  size: 'lg',
  fallback: 'machine',
  eager: false,
})

const failed = ref(false)
const transform = ref<TrimTransform>(props.src ? (cachedTrim(props.src) ?? { scale: 1, tx: 0, ty: 0 }) : { scale: 1, tx: 0, ty: 0 })

watch(() => props.src, next => {
  failed.value = false
  transform.value = next ? (cachedTrim(next) ?? { scale: 1, tx: 0, ty: 0 }) : { scale: 1, tx: 0, ty: 0 }
})

const fallbackIcon = computed(() => {
  if (props.fallback === 'fluid') return 'droplet'
  if (props.fallback === 'item') return 'cube'
  return 'cpu'
})

const fallbackSize = computed(() => {
  if (props.size === 'sm') return 14
  if (props.size === 'md') return 20
  if (props.size === 'xl') return 30
  return 24
})

const imgStyle = computed(() => trimStyle(transform.value))

function onLoad(event: Event) {
  const image = event.target as HTMLImageElement | null
  if (!image || !props.src) return
  transform.value = measureIconTrim(image, props.src)
}

function onError() {
  failed.value = true
}
</script>

<template>
  <span class="asset-icon" :class="'size-' + size" aria-hidden="true">
    <img
      v-if="src && !failed"
      :key="src"
      :src="src"
      alt=""
      :loading="eager ? 'eager' : 'lazy'"
      decoding="async"
      :style="imgStyle"
      @load="onLoad"
      @error="onError"
    >
    <UiIcon v-else :name="fallbackIcon" :size="fallbackSize" />
  </span>
</template>
