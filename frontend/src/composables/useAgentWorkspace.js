import { computed, ref, shallowRef } from 'vue'

export const agentWorkspaceHost = shallowRef(null)
export const agentWorkspaceSessionId = ref('')
export const agentWorkspaceDraft = ref(false)
export const agentWorkspaceActive = computed(() => Boolean(agentWorkspaceSessionId.value) || agentWorkspaceDraft.value)
