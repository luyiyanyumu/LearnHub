<script setup>
import { ref } from 'vue'
import MermaidPreview from './MermaidPreview.vue'
import NoteDiagramCanvas from './NoteDiagramCanvas.vue'
import NoteDiagramStudio from './NoteDiagramStudio.vue'

// Keep the dialog's mount point out of Tiptap's NodeViewWrapper slot. In
// split view the editor refreshes source line attributes while the dialog
// closes, and can replace the slot's empty comment before the next open.
defineProps({ model: Object, source: String, active: Boolean, studio: Object, commit: Function })
const emit = defineEmits(['edit', 'close'])
const fallback = ref(null)
defineExpose({ openViewer: () => fallback.value?.openViewer() })
</script>

<template>
  <div v-show="active" contenteditable="false" class="diagram-content">
    <NoteDiagramCanvas v-if="model" :model="model" inline @edit="emit('edit', $event)" />
    <MermaidPreview v-else ref="fallback" :source="source" :active="active" />
    <NoteDiagramStudio v-if="studio" :model="studio.model" :editable="studio.editable" :initial="studio.initial"
                       :commit="commit" @close="emit('close')" />
  </div>
</template>
