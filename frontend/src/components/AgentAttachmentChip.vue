<script setup>
import { onBeforeUnmount } from 'vue'
import { Document } from '@element-plus/icons-vue'

const props = defineProps({ item: { type: Object, required: true }, disabled: Boolean })
defineEmits(['remove'])
const preview = /^(image\/(png|jpeg|gif|webp|bmp|avif))$/i.test(props.item.file.type)
  ? URL.createObjectURL(props.item.file) : ''
onBeforeUnmount(() => { if (preview) URL.revokeObjectURL(preview) })
</script>

<template>
  <li class="attachment-chip">
    <img v-if="preview" :src="preview" alt="" />
    <Document v-else class="file-icon" aria-hidden="true" />
    <span :title="item.name">{{ item.name }}</span>
    <button type="button" :aria-label="'移除 ' + item.name" :disabled="disabled" @click="$emit('remove')">×</button>
  </li>
</template>

<style scoped>
.attachment-chip {
  display: inline-flex; align-items: center; gap: 5px; min-width: 0; max-width: 100%;
  padding: 3px 4px 3px 6px; border: 1px solid var(--app-border); border-radius: 8px;
  background: var(--app-bg); color: var(--app-text-1); font-size: 12px;
}
.attachment-chip img { width: 30px; height: 30px; border-radius: 4px; object-fit: contain; }
.file-icon { width: 18px; height: 18px; flex: none; color: var(--app-text-2); }
.attachment-chip span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.attachment-chip button { cursor: pointer; background: transparent; color: var(--app-text-2); border: 0; width: 26px; height: 26px; flex: none; font-size: 18px; }
.attachment-chip button:focus-visible { outline: 2px solid var(--app-brand-deep); }
</style>
