<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { ChatDotRound } from '@element-plus/icons-vue'
import { skin } from '../composables/useTheme'
import fireflyPet from '../assets/firefly-pet.webp'

const props = defineProps({
  host: { type: Object, default: null },
  toolbarHost: { type: Object, default: null },
})
const inToolbar = computed(() => !props.host && !!props.toolbarHost)
defineEmits(['open'])
const button = ref(null)

// Keep the button in the active dialog's tab order. The browser's top layer
// also keeps its position relative to the viewport inside a clipped dialog.
watch([button, () => props.host, inToolbar], () => {
  const el = button.value
  if (!inToolbar.value && el?.isConnected && el.showPopover && !el.matches(':popover-open')) el.showPopover()
}, { flush: 'post' })

defineExpose({ focus: () => nextTick(() => button.value?.focus({ preventScroll: true })) })
</script>

<template>
  <Teleport :to="host || toolbarHost || 'body'">
    <button ref="button" type="button" :popover="inToolbar ? undefined : 'manual'"
      :class="inToolbar ? 'agent-shortcut' : 'agent-edge-tab'" aria-label="打开智能体"
      aria-haspopup="dialog" title="打开智能体" @click="$emit('open')">
      <img v-if="skin === 'firefly'" :src="fireflyPet" alt="" draggable="false" />
      <ChatDotRound v-else aria-hidden="true" />
      <span>智能体</span>
    </button>
  </Teleport>
</template>

<style scoped>
.agent-shortcut {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  border: 1px solid transparent;
  border-radius: var(--radius);
  background: var(--app-brand-soft);
  color: var(--app-brand-deep);
  padding: 0 11px;
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}
.agent-shortcut svg { width: 17px; height: 17px; }
.agent-shortcut img { width: 26px; height: 26px; object-fit: contain; }
.agent-shortcut:hover { border-color: color-mix(in srgb, var(--app-brand) 50%, transparent); }
@media (max-width: 960px) {
  .agent-shortcut { width: 32px; padding: 0; }
  .agent-shortcut span { display: none; }
}
.agent-edge-tab {
  position: fixed;
  inset: 62% 0 auto auto;
  z-index: 60;
  transform: translateY(-50%);
  margin: 0;
  padding: 11px 6px;
  width: 36px;
  border: 1px solid color-mix(in srgb, var(--app-brand) 24%, var(--app-border));
  border-right: 0;
  border-radius: var(--radius-lg) 0 0 var(--radius-lg);
  color: var(--app-brand-deep);
  background: var(--app-card);
  box-shadow: var(--shadow-md);
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.2;
  text-align: center;
  cursor: pointer;
}
.agent-edge-tab svg, .agent-edge-tab img {
  display: block;
  width: 19px;
  height: 19px;
  margin: 0 auto 7px;
  object-fit: contain;
}
.agent-edge-tab span { writing-mode: vertical-rl; letter-spacing: 1px; }
.agent-edge-tab:hover { border-color: var(--app-brand); background: var(--app-brand-soft); }
.agent-edge-tab:focus-visible { outline: 2px solid var(--app-brand-deep); outline-offset: -3px; }
.agent-edge-tab::backdrop { pointer-events: none; }
@media (max-width: 520px), (max-height: 540px) {
  .agent-edge-tab { width: 32px; padding: 10px 5px; }
  .agent-edge-tab span { display: none; }
  .agent-edge-tab svg, .agent-edge-tab img { margin-bottom: 0; }
}
</style>
