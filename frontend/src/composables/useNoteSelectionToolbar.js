import { ref } from 'vue'

const storageKey = 'learnhub-note-selection-toolbar-hidden'

// An appearance preference shared by all open drafts, independent of note content.
export const noteSelectionToolbarVisible = ref(true)
try {
  noteSelectionToolbarVisible.value = localStorage.getItem(storageKey) !== '1'
} catch {
  // Storage can be unavailable in private browsing.
}

export function setNoteSelectionToolbarVisible(visible) {
  noteSelectionToolbarVisible.value = visible
  try {
    if (visible) localStorage.removeItem(storageKey)
    else localStorage.setItem(storageKey, '1')
  } catch {
    // Keep the user's choice for this session.
  }
}
