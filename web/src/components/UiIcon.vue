<script setup lang="ts">
export type IconName =
  | 'brand' | 'cpu' | 'alert' | 'chart' | 'bell-off' | 'audit' | 'settings'
  | 'search' | 'star' | 'star-fill' | 'copy' | 'terminal' | 'teleport'
  | 'sun' | 'moon' | 'refresh' | 'bolt' | 'flame' | 'layers' | 'grid' | 'list'
  | 'chevron-down' | 'chevron-right' | 'chevron-left' | 'close' | 'check'
  | 'shield' | 'folder' | 'edit' | 'trash' | 'plus' | 'droplet' | 'cube'
  | 'clock' | 'activity' | 'user' | 'sliders' | 'eye' | 'eye-off' | 'bell' | 'expand' | 'filter'

withDefaults(defineProps<{ name: IconName; size?: number; spin?: boolean }>(), { size: 15, spin: false })
</script>

<template>
  <svg
    class="ui-icon"
    :class="{ spinning: spin }"
    :width="size"
    :height="size"
    viewBox="0 0 20 20"
    fill="none"
    stroke="currentColor"
    stroke-width="1.65"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <template v-if="name === 'brand'">
      <polygon points="10 2 17 6 17 14 10 18 3 14 3 6" />
      <path d="M10 2v16M3 6l7 4 7-4" />
    </template>
    <template v-else-if="name === 'cpu'">
      <rect x="5" y="5" width="10" height="10" rx="1.8" />
      <rect x="8" y="8" width="4" height="4" rx="0.6" />
      <path d="M8 2.5v2.5M12 2.5v2.5M8 15v2.5M12 15v2.5M2.5 8h2.5M2.5 12h2.5M15 8h2.5M15 12h2.5" />
    </template>
    <template v-else-if="name === 'alert'">
      <path d="M10 3.2 17.2 16a1 1 0 0 1-.87 1.5H3.67A1 1 0 0 1 2.8 16L10 3.2Z" />
      <path d="M10 8v4M10 14.5h.01" />
    </template>
    <template v-else-if="name === 'chart'">
      <path d="M3 16.5h14M4.5 13l3.5-4 3 2.5 4.5-6" />
    </template>
    <template v-else-if="name === 'bell-off'">
      <path d="M7.5 15.5a2.5 2.5 0 0 0 5 0M15 13.5H4.5c.8-1 1.3-2.3 1.3-4.3 0-1.1.3-2 .9-2.8" />
      <path d="M10 3.5a4.2 4.2 0 0 1 4.2 4.2v1.8M3 3l14 14" />
    </template>
    <template v-else-if="name === 'audit'">
      <rect x="4" y="2.8" width="12" height="14.4" rx="1.8" />
      <path d="M7 7.2h6M7 10.2h6M7 13.2h4" />
    </template>
    <template v-else-if="name === 'settings'">
      <circle cx="10" cy="10" r="2.7" />
      <path d="M10 2.5v2M10 15.5v2M3.5 6.25l1.73 1M14.77 12.75l1.73 1M3.5 13.75l1.73-1M14.77 7.25l1.73-1" />
    </template>
    <template v-else-if="name === 'search'">
      <circle cx="9" cy="9" r="5.5" />
      <path d="m13.2 13.2 3.8 3.8" />
    </template>
    <template v-else-if="name === 'star'">
      <path d="m10 2.8 2.2 4.5 5 .7-3.6 3.5.85 5-4.45-2.35L5.55 16.5l.85-5L2.8 8l5-.7L10 2.8Z" />
    </template>
    <template v-else-if="name === 'star-fill'">
      <path fill="currentColor" d="m10 2.8 2.2 4.5 5 .7-3.6 3.5.85 5-4.45-2.35L5.55 16.5l.85-5L2.8 8l5-.7L10 2.8Z" />
    </template>
    <template v-else-if="name === 'copy'">
      <rect x="7" y="7" width="9.5" height="9.5" rx="1.6" />
      <path d="M4.5 13H4a1.5 1.5 0 0 1-1.5-1.5V4A1.5 1.5 0 0 1 4 2.5h7.5A1.5 1.5 0 0 1 13 4v.5" />
    </template>
    <template v-else-if="name === 'terminal'">
      <rect x="2.5" y="3.5" width="15" height="13" rx="2" />
      <path d="m6 8 2.5 2L6 12M10.5 12H14" />
    </template>
    <template v-else-if="name === 'teleport'">
      <circle cx="10" cy="10" r="6.5" />
      <circle cx="10" cy="10" r="2.2" />
      <path d="M10 1.8v2.2M10 16v2.2M1.8 10H4M16 10h2.2" />
    </template>
    <template v-else-if="name === 'sun'">
      <circle cx="10" cy="10" r="3.4" />
      <path d="M10 2.4v1.8M10 15.8v1.8M2.4 10h1.8M15.8 10h1.8M4.6 4.6l1.3 1.3M14.1 14.1l1.3 1.3M15.4 4.6l-1.3 1.3M5.9 14.1l-1.3 1.3" />
    </template>
    <template v-else-if="name === 'moon'">
      <path d="M16.2 12.6A6.8 6.8 0 0 1 7.4 3.8a6.8 6.8 0 1 0 8.8 8.8Z" />
    </template>
    <template v-else-if="name === 'refresh'">
      <path d="M16.2 10a6.2 6.2 0 1 1-1.5-4.1" />
      <path d="M16.2 3.6v3.2H13" />
    </template>
    <template v-else-if="name === 'bolt'">
      <path d="M11.2 2.5 4.8 11h4.6l-.6 6.5 6.4-8.5h-4.6l.6-6.5Z" />
    </template>
    <template v-else-if="name === 'flame'">
      <path d="M10.2 2.8c2.6 2.7 4.8 5 4.8 8.2a5 5 0 0 1-10 0c0-2.1 1.1-3.9 2.3-5.2.1 1.4.8 2.2 1.7 2.4-.3-2 .1-3.8 1.2-5.4Z" />
    </template>
    <template v-else-if="name === 'layers'">
      <polygon points="10 3 17 6.8 10 10.6 3 6.8" />
      <path d="m3 10.4 7 3.8 7-3.8M3 13.8l7 3.8 7-3.8" />
    </template>
    <template v-else-if="name === 'grid'">
      <rect x="3" y="3" width="5.8" height="5.8" rx="1.2" />
      <rect x="11.2" y="3" width="5.8" height="5.8" rx="1.2" />
      <rect x="3" y="11.2" width="5.8" height="5.8" rx="1.2" />
      <rect x="11.2" y="11.2" width="5.8" height="5.8" rx="1.2" />
    </template>
    <template v-else-if="name === 'list'">
      <path d="M4 5.5h12M4 10h12M4 14.5h12" />
    </template>
    <template v-else-if="name === 'chevron-down'">
      <path d="m5.5 7.5 4.5 5 4.5-5" />
    </template>
    <template v-else-if="name === 'chevron-right'">
      <path d="m7.5 5.5 5 4.5-5 4.5" />
    </template>
    <template v-else-if="name === 'chevron-left'">
      <path d="m12.5 5.5-5 4.5 5 4.5" />
    </template>
    <template v-else-if="name === 'close'">
      <path d="m5 5 10 10M15 5 5 15" />
    </template>
    <template v-else-if="name === 'check'">
      <path d="m4.5 10.5 3.6 3.5L15.5 6" />
    </template>
    <template v-else-if="name === 'shield'">
      <path d="M10 2.6 16.5 5v4.6c0 3.8-2.6 6.8-6.5 8-3.9-1.2-6.5-4.2-6.5-8V5L10 2.6Z" />
    </template>
    <template v-else-if="name === 'folder'">
      <path d="M2.8 5.2a1.4 1.4 0 0 1 1.4-1.4h3.5l1.6 1.8h6.5a1.4 1.4 0 0 1 1.4 1.4v7.6a1.4 1.4 0 0 1-1.4 1.4H4.2a1.4 1.4 0 0 1-1.4-1.4V5.2Z" />
    </template>
    <template v-else-if="name === 'edit'">
      <path d="M13.5 3.5 16.5 6.5 7.2 15.8H4.2v-3l9.3-9.3Z" />
    </template>
    <template v-else-if="name === 'trash'">
      <path d="M4 5.5h12M7.5 5.5V4a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1v1.5M5.8 5.5l.7 10.6a1.2 1.2 0 0 0 1.2 1.1h4.6a1.2 1.2 0 0 0 1.2-1.1l.7-10.6" />
    </template>
    <template v-else-if="name === 'plus'">
      <path d="M10 4v12M4 10h12" />
    </template>
    <template v-else-if="name === 'droplet'">
      <path d="M10 3.2s5 5.3 5 8.6a5 5 0 0 1-10 0c0-3.3 5-8.6 5-8.6Z" />
    </template>
    <template v-else-if="name === 'cube'">
      <polygon points="10 2.8 16.5 6.4 16.5 13.6 10 17.2 3.5 13.6 3.5 6.4" />
      <path d="M3.5 6.4 10 10l6.5-3.6M10 10v7.2" />
    </template>
    <template v-else-if="name === 'clock'">
      <circle cx="10" cy="10" r="7" />
      <path d="M10 6v4.2l2.8 1.6" />
    </template>
    <template v-else-if="name === 'activity'">
      <path d="M2.5 10h3.3l2.2-5 3.5 10 2.3-5h3.7" />
    </template>
    <template v-else-if="name === 'user'">
      <circle cx="10" cy="7" r="3.2" />
      <path d="M4.2 16.8a5.8 5.8 0 0 1 11.6 0" />
    </template>
    <template v-else-if="name === 'sliders'">
      <path d="M3.5 5.5h13M3.5 10h13M3.5 14.5h13" />
      <circle cx="7" cy="5.5" r="1.5" fill="var(--panel)" />
      <circle cx="13" cy="10" r="1.5" fill="var(--panel)" />
      <circle cx="8.5" cy="14.5" r="1.5" fill="var(--panel)" />
    </template>
    <template v-else-if="name === 'eye'">
      <path d="M2.2 10s3-5 7.8-5 7.8 5 7.8 5-3 5-7.8 5-7.8-5-7.8-5Z" />
      <circle cx="10" cy="10" r="2.2" />
    </template>
    <template v-else-if="name === 'eye-off'">
      <path d="M3 3l14 14M8.5 8.5a2.2 2.2 0 0 0 3 3" />
      <path d="M6.4 5.8A8.6 8.6 0 0 1 10 5c4.8 0 7.8 5 7.8 5a13 13 0 0 1-2.5 3.1M4.4 7.3A13 13 0 0 0 2.2 10s3 5 7.8 5c1.1 0 2.2-.2 3.1-.6" />
    </template>
    <template v-else-if="name === 'bell'">
      <path d="M7.5 15.5a2.5 2.5 0 0 0 5 0M15.5 13.5H4.5c.9-1 1.4-2.3 1.4-4.3a4.1 4.1 0 1 1 8.2 0c0 2 .5 3.3 1.4 4.3Z" />
    </template>
    <template v-else-if="name === 'expand'">
      <path d="M12.5 3.5h4v4M7.5 16.5h-4v-4M16.5 3.5l-5 5M3.5 16.5l5-5" />
    </template>
    <template v-else-if="name === 'filter'">
      <path d="M3 4.5h14l-5.2 6.2v4.6l-3.6 1.5v-6.1L3 4.5Z" />
    </template>
  </svg>
</template>
