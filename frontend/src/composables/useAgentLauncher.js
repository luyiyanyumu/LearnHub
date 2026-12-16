import { ref } from 'vue'

const storageKey = 'learnhub-agent-launcher-hidden'

function readVisibility() {
  try {
    return localStorage.getItem(storageKey) !== '1'
  } catch {
    return true
  }
}

export const agentLauncherVisible = ref(readVisibility())

export function setAgentLauncherVisible(visible) {
  agentLauncherVisible.value = visible
  try {
    if (visible) localStorage.removeItem(storageKey)
    else localStorage.setItem(storageKey, '1')
  } catch {
    // 浏览器限制存储时，当前页面仍保留用户的选择。
  }
}
