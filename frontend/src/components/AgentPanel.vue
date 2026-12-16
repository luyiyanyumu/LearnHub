<script setup>
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, reactive, ref, watchEffect } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, ChatDotRound, ChatLineSquare, Close, CopyDocument, Delete, Document, Plus, Right, Setting } from '@element-plus/icons-vue'
import { aiApi, categoryApi, noteApi, modelApi, settingsApi } from '../api'
import { fixHtmlQuotes } from '../utils/htmlQuotes'
import { mermaidFrameHtml } from '../utils/mermaidPreview.js'
import {
  AGENT_NOTE_CONTEXT_EVENT,
  AGENT_NOTE_MERGE_EVENT,
  AGENT_NOTE_MERGE_RESULT_EVENT,
} from '../utils/agentNoteMerge'
import { isDark, skin } from '../composables/useTheme'
import AgentEdgeTab from './AgentEdgeTab.vue'
import AgentAttachmentChip from './AgentAttachmentChip.vue'
import { useChatAttachments } from '../composables/useChatAttachments.js'
import { agentWorkspaceDraft } from '../composables/useAgentWorkspace.js'
import { agentLauncherVisible } from '../composables/useAgentLauncher.js'
import { noteTabs } from '../composables/useNoteTabs.js'
import fireflyPet from '../assets/firefly-pet.webp'
import { AGENT_NOTE_UPDATED_EVENT, matchesOpenNote, parseActionResult, prepareAgentNote, insertAgentNote } from '../utils/agentNoteEdit'
import { retrievalChannels, retrievalGroups, retrievalKey, retrievalSourcePath, retrievalTitle, retrievalTooltip } from '../utils/retrievalDisplay'
import { groundingDisplay } from '../utils/groundingDisplay'
import { MODEL_CONFIGURATION_CHANGED_EVENT, chatProfiles, chatProfileSelection } from '../utils/modelProfileView'
import AgentRunTrace from './AgentRunTrace.vue'
import { createChatRunGate, interruptProgress, restoredProgress, upsertProgress } from '../utils/agentProgress.js'
import { normalizeReplyActions, followUpMessage, pendingNoteId } from '../utils/replyActions.js'
import {
  CONTENT_BATCH_ACTION, batchAppliedNoteEdits, batchNoteIds, batchReceipts,
  batchStatusLabels, batchTypeLabels, findDirtyBatchTab, readBatchResult,
} from '../utils/agentContentBatch.js'
import { SOURCE_PATCH_ACTION, isSourcePatchPreview, readSourcePatchResult, sourcePatchReceipts } from '../utils/agentSourcePatch.js'

/**
 * Markdown 预览（md-editor-v3）体积很大：整包 + 样式约 310 KB，
 * 而它只在「抽屉第一次打开 / 保存对话框第一次打开」时才用得到。
 *
 * 做成异步组件后，动态 import 是在组件**实例化**时才触发的 ——
 * el-drawer / el-dialog 的内容都是首次打开才渲染，所以首屏完全不会下载它。
 *
 * 加载顺序很重要：mdEditorSetup 里才会注册 markdown-it 的 ::: 提示块扩展，
 * 必须先 await 它，再返回 MdPreview，否则第一批渲染的 ::: 块认不出来。
 */
const MdPreview = defineAsyncComponent(() =>
  Promise.all([import('../utils/mdEditorSetup'), import('md-editor-v3')]).then(([, m]) => m.MdPreview),
)

const router = useRouter()
const emit = defineEmits(['open-model-settings'])

function openRetrievedSource(hit) {
  const path = retrievalSourcePath(hit)
  if (!path) return
  if (router.resolve(path).fullPath === router.currentRoute.value.fullPath && hit.type === 'wiki') {
    window.dispatchEvent(new CustomEvent('lh-open-wiki', { detail: hit }))
  } else router.push(path)
}

/**
 * 嵌入模式：不在抽屉里、而作为**左侧导航的"智能体"页**整页显示。
 * <p>为什么用 prop 而不是再写一个页面组件：对话逻辑（工具调用、待确认写操作、
 * 保存为笔记、流式事件…）有一千行，复制一份必然发散 —— 两处行为会慢慢不一样，
 * 而"智能体在哪都能用"恰恰要求行为完全一致。
 */
const props = defineProps({
  embedded: { type: Boolean, default: false },
  workspaceHost: { type: Object, default: null },
  overlayHost: { type: Object, default: null },
  toolbarHost: { type: Object, default: null },
  /**
   * 是否显示面板自带的会话条与列表。
   * <p>嵌入模式（智能体页）下会话有**自己的侧栏**，所以那边传 false，
   * 让"会话管理"只有侧栏一个入口；抽屉模式仍用面板内的折叠列表。
   */
  showSessionBar: { type: Boolean, default: true },
})

const open = ref(false)
const drawerHost = ref(null)
const inline = computed(() => props.embedded || Boolean(props.workspaceHost && !open.value))
const panelHost = computed(() => inline.value ? props.workspaceHost : drawerHost.value)
const drawerTarget = computed(() =>
  props.overlayHost?.closest('dialog[open]') || props.overlayHost?.ownerDocument.fullscreenElement || 'body')
const visible = computed(() => inline.value || open.value)
const isFireflySkin = computed(() => skin.value === 'firefly')
const launcherRef = ref(null)
const closePanelRef = ref(null)
let settingsRequested = false

function openPanel() {
  open.value = true
}

function closePanel() {
  open.value = false
}

function requestModelSettings() {
  if (!open.value) return emit('open-model-settings')
  // Wait until the drawer releases its focus trap before opening the settings dialog.
  settingsRequested = true
  closePanel()
}

function focusDrawer() {
  if (open.value && !drawerHost.value?.contains(document.activeElement)) {
    closePanelRef.value?.focus({ preventScroll: true })
  }
}

async function restoreLauncherFocus() {
  // Element Plus emits "closed" before its final model update on Escape.
  open.value = false
  await nextTick()
  if (!open.value) launcherRef.value?.focus()
  if (settingsRequested && !open.value) emit('open-model-settings')
  settingsRequested = false
}

const configured = ref(true)
const busy = ref(false)
const input = ref('')
const { files: draftFiles, error: attachmentError, preparing, paste: pasteAttachments,
  remove: removeAttachment, reset: resetAttachments, prepare: prepareAttachments } = useChatAttachments()
const inputRef = ref(null)
const listRef = ref(null)
const messages = ref([])
const followingLatest = ref(true)
const runGate = createChatRunGate()
let viewRevision = 0
let sessionLoadVersion = 0
let mergeTimer = null
let mergeController = null
const localActionControllers = new Set()

function detachRun() {
  resetAttachments()
  viewRevision++
  sessionLoadVersion++
  runGate.invalidate()
  for (const controller of localActionControllers) controller.abort()
  localActionControllers.clear()
  mergeController = null
  busy.value = false
  if (mergeTarget.value) mergeTarget.value.mergePending = false
  mergeTarget.value = null
  mergeRequest.value = null
  clearTimeout(mergeTimer)
}

/**
 * 「我现在开着哪篇笔记」——由笔记编辑页广播（见 utils/agentNoteMerge.js）。
 *
 * 为什么要有它：在笔记页里打开悬浮窗，问的问题天然是关于这篇笔记的，
 * 那么回答的归宿也就不该是"另存成一篇新笔记"（那会得到一堆零碎小笔记），
 * 而是**融进当前这篇**。面板不必知道编辑页长什么样，只认这个广播。
 */
const activeNote = ref(null)

function sameActiveNote(captured, prepared) {
  const current = activeNote.value
  if (!captured || !current) return false
  if (captured.editorKey && current.editorKey) {
    if (captured.editorKey !== current.editorKey) return false
    return captured.isNew || matchesOpenNote(captured.noteId, current.noteId)
  }
  return captured.noteId != null
    ? matchesOpenNote(captured.noteId, current.noteId)
    : current === captured || (!!prepared?.noteId && matchesOpenNote(prepared.noteId, current.noteId))
}

async function prepareCapturedNote(note, isCurrent, signal) {
  const prepared = await prepareAgentNote({ noteId: note.noteId, editorKey: note.editorKey, allowNew: !!note.isNew, signal })
  if (!isCurrent() || !sameActiveNote(note, prepared)) {
    throw new Error('笔记或会话已切换，本次操作已停止；请在目标笔记中重新发起。')
  }
  if (!prepared?.noteId || prepared.dirty) throw new Error('当前笔记未能完成自动保存，请重试；草稿仍保留在编辑器中。')
  return prepared
}

/**
 * 会话 id：存 localStorage，刷新后接着聊。
 * <p>上下文由**后端**从事件日志投影，前端不再自己拼 history ——
 * 原来那段「filter + slice(0, -1)、曾误写成 slice(0, -2)」的历史组装逻辑因此整体删除：
 * 少一处只有注释能解释清楚、而且真的写错过一次的地方。
 */
const SESSION_KEY = 'lh-agent-session'
const sessionId = ref(localStorage.getItem(SESSION_KEY) || '')
watchEffect(() => {
  if (!props.embedded) agentWorkspaceDraft.value = !sessionId.value && Boolean(input.value.trim() || draftFiles.value.length || busy.value)
})


// ------------------------------------------------------------------
// 会话版块 + 会话级模型
// ------------------------------------------------------------------

/** 会话列表（库里全部会话，按最后活动倒序） */
const sessions = ref([])
const showSessions = ref(false)
const sessionButton = ref(null)
const conversationTitle = computed(() => sessions.value.find(s => s.id === sessionId.value)?.title || '智能体助手')
/** 已配置的模型档案（可无限新增多个） */
const modelProfiles = ref([])
/** 本会话指定的档案 id；空 = 跟随任务分工表 */
const chatProfile = ref('')

const currentModelLabel = computed(() => {
  const p = modelProfiles.value.find((x) => x.id === chatProfile.value)
  if (p) {
    return `代码答疑 · ${p.name}（${p.model}）`
  }
  return '代码答疑 · 默认（当前生效档案）'
})

async function loadSessions() {
  try {
    sessions.value = await modelApi.sessions(50)
  } catch (e) {
    sessions.value = []
  }
}

async function loadModelProfiles() {
  try {
    const d = await modelApi.profiles()
    modelProfiles.value = chatProfiles(d.profiles)
    chatProfile.value = chatProfileSelection(modelProfiles.value, chatProfile.value)
  } catch (e) {
    modelProfiles.value = []
  }
}

/** 切换会话：把该会话的历史读进来，并带上它自己记的模型 */
async function switchSession(id) {
  if (showSessions.value) sessionButton.value?.focus({ preventScroll: true })
  if (id === sessionId.value) {
    showSessions.value = false
    return
  }
  detachRun()
  sessionId.value = id
  localStorage.setItem(SESSION_KEY, id)
  messages.value = []
  pending.value = []
  showSessions.value = false
  const s = sessions.value.find((x) => x.id === id)
  chatProfile.value = chatProfileSelection(modelProfiles.value, s?.modelProfileId)
  await loadSession()
  notifyCurrentSession()
}

/** 会话换模型：**同时写库**，这样下次打开这个会话还是这个模型 */
async function onProfileChange(v) {
  if (v && !chatProfileSelection(modelProfiles.value, v)) return
  if (!sessionId.value) {
    return // 还没建会话，下一次提问时后端会按请求体里的档案建
  }
  try {
    await modelApi.setSessionModel(sessionId.value, v || '')
    ElMessage.success(v ? '本会话已固定使用该模型' : '本会话已改为默认（当前生效档案）')
    await loadSessions()
    notifyCurrentSession()
  } catch (e) {
    /* 拦截器已提示 */
  }
}

async function removeSession(s) {
  try {
    await ElMessageBox.confirm(
      `删除会话「${s.title || '新对话'}」及其全部消息？笔记和资料不受影响。`,
      '删除会话',
      { customClass: 'agent-owned-overlay', type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await modelApi.removeSession(s.id)
    ElMessage.success('已删除')
    if (s.id === sessionId.value) {
      detachRun()
      // 删的正是当前会话：清空面板，下一次提问自动开新会话
      sessionId.value = ''
      localStorage.removeItem(SESSION_KEY)
      messages.value = []
      pending.value = []
      chatProfile.value = ''
      notifyCurrentSession()
    }
    window.dispatchEvent(new Event('lh-agent-sessions-changed'))
    await loadSessions()
  } catch (e) {
    /* 拦截器已提示 */
  }
}

/**
 * 刷新后恢复对话。
 * 不做这一步会出现最别扭的状态：模型记得上一轮，面板却是空的。
 */
async function loadSession() {
  if (!sessionId.value || busy.value) return
  const requestedId = sessionId.value
  const revision = viewRevision
  const loadVersion = ++sessionLoadVersion
  const isCurrent = () => revision === viewRevision && loadVersion === sessionLoadVersion && requestedId === sessionId.value
  try {
    const s = await aiApi.session(requestedId)
    if (!isCurrent() || pending.value.some(a => resolvingActions.value.has(a.id) || checkingActions.value.has(a.id))) return
    messages.value = (s?.messages || []).map((m, i) => ({
      id: Date.now() + i,
      role: m.role,
      content: m.content,
      attachments: m.attachments || [],
      events: m.events || [],
      progress: restoredProgress(m.progress, m.events),
      elapsedMs: m.elapsedMs || 0,
      // 思考过程（thinking 模型才有）：刷新后由事件流还原，和当轮显示同一套渲染
      reasoning: m.reasoning || '',
      toolUsed: !!m.toolUsed,
      grounding: m.grounding,
      groundingStatus: groundingDisplay(m.grounding),
      replyActions: normalizeReplyActions(m.replyActions),
      noteId: m.noteId ?? s.noteId ?? null,
    }))
    pending.value = s.pendingActions || []
    scrollBottom(true)
  } catch (e) {
    if (!isCurrent()) return
    // A transient network failure must not silently abandon the user's conversation.
    if (e?.response?.status === 404) newChat()
  }
}

/** 新对话：只丢本地引用；旧会话仍留在库里（可审计、可回看） */
function newChat() {
  detachRun()
  sessionId.value = ''
  localStorage.removeItem(SESSION_KEY)
  messages.value = []
  pending.value = []
  input.value = ''
  followingLatest.value = true
  notifyCurrentSession()
}

/**
 * 待确认的写操作。
 * 在用户点「确认执行」之前，后端**不会**动数据库 —— 这是防"AI 误改笔记"的关键一环。
 * 刷新后由 loadSession() 重新取回（否则待确认项会变成无法点击的死状态）。
 */
const pending = ref([])
const resolvingActions = ref(new Set())
const checkingActions = ref(new Set())
const uncertainActions = ref(new Set())

function notifyLearningActivity() {
  window.dispatchEvent(new CustomEvent('lh-learning-activity-changed'))
}

function actionContext(a) {
  const ownerSession = sessionId.value
  const ownerRevision = viewRevision
  return {
    isCurrent: () => ownerSession === sessionId.value && ownerRevision === viewRevision,
    message: [...messages.value].reverse().find(m => m.role === 'assistant' && m.progress?.some(step => String(step.actionId) === String(a.id)))
      || [...messages.value].reverse().find(m => m.role === 'assistant'),
  }
}

function actionLocked(a) {
  return resolvingActions.value.has(a.id) || checkingActions.value.has(a.id) || uncertainActions.value.has(a.id) || a.status === 'executing'
}

function showActionOutcome(a, approve, succeeded, hint, context, receipt = null) {
  if (!context.isCurrent()) return
  sessionLoadVersion++
  let last = context.message
  if (receipt && (!last || !messages.value.includes(last))) {
    messages.value.push({ role: 'assistant', content: '', events: [], progress: [] })
    last = messages.value.at(-1)
  }
  if (last && messages.value.includes(last)) {
    last.events = [...(last.events || []), hint]
    last.progress = (last.progress || []).map(step => String(step.actionId) === String(a.id)
      ? { ...step, status: approve && !succeeded ? 'error' : 'completed', detail: hint }
      : step)
    last.progress = upsertProgress(last.progress, {
      id: `approval-${a.id}`, kind: 'update', status: approve && !succeeded ? 'error' : 'completed',
      title: hint, toolName: a.toolName, ...(receipt ? { actionId: a.id, ...receipt } : {}),
    })
    if (!receipt) {
      const tail = approve
        ? `\n\n（${succeeded ? '已确认执行' : '执行失败'}：${hint}）`
        : `\n\n（已取消，未做任何改动：${a.summary || ''}）`
      last.content = (last.content || '') + tail
    }
    scrollBottom()
  }
  uncertainActions.value.delete(a.id)
  pending.value = pending.value.filter(x => x.id !== a.id)
}

function notifyBatchOutcome(receipt, succeeded, hint, context) {
  for (const edit of batchAppliedNoteEdits(receipt)) {
    window.dispatchEvent(new CustomEvent(AGENT_NOTE_UPDATED_EVENT, { detail: edit }))
  }
  const applied = receipt?.items.some(item => item?.status === 'applied')
  if (applied) notifyLearningActivity()
  if (!context.isCurrent()) return
  if (succeeded) ElMessage.success(hint)
  else if (applied) ElMessage.warning(hint)
  else ElMessage.error(hint)
}

/** Reconcile an interrupted approval with a GET; never replay its stored write. */
async function checkActionState(a, context = actionContext(a)) {
  if (checkingActions.value.has(a.id)) return
  sessionLoadVersion++
  checkingActions.value.add(a.id)
  try {
    const state = await aiApi.actionState(a.id)
    const status = state?.status
    const approved = status === 'approved' || status === 'executed'
    const batch = a.toolName === CONTENT_BATCH_ACTION
    const sourcePatch = a.toolName === SOURCE_PATCH_ACTION
    // Status only confirms the write. The editor reads the latest note by the stored target ID.
    if (!batch && !sourcePatch && approved && (a.toolName !== 'run_app_command' || a.preview?.command === 'note.update')) {
      const noteId = pendingNoteId(a)
      if (noteId != null) window.dispatchEvent(new CustomEvent(AGENT_NOTE_UPDATED_EVENT, { detail: { noteId, changed: true } }))
    }
    if (['approved', 'executed', 'failed', 'rejected'].includes(status)) {
      const rejected = status === 'rejected'
      const batchResult = batch && !rejected ? readBatchResult(state) : null
      const sourceResult = sourcePatch && !rejected ? readSourcePatchResult(state) : null
      const succeeded = approved && (!sourcePatch || sourceResult?.ok === true)
      const hint = batchResult?.hint || batchResult?.error || sourceResult?.hint || sourceResult?.error
        || (sourcePatch && approved ? '源码写入回执暂不可用' : '')
        || `${approved ? '已执行' : rejected ? '已取消' : '执行失败'}：${state.summary || a.summary || '本次操作'}`
      if (batch && !rejected) notifyBatchOutcome(batchResult, approved, hint, context)
      else if (sourcePatch && !rejected && context.isCurrent()) {
        if (succeeded) ElMessage.success(hint)
        else ElMessage.error(hint)
      } else if (context.isCurrent()) {
        if (approved) { notifyLearningActivity(); ElMessage.success(hint) }
        else if (rejected) ElMessage.info(hint)
        else ElMessage.error(hint)
      }
      const receipt = batchResult ? { batchResult } : sourceResult ? { sourceResult } : null
      showActionOutcome(a, !rejected, succeeded, hint, context, receipt)
      return
    }
    if (!context.isCurrent()) return
    if (status !== 'pending' && status !== 'executing') throw new Error('Unknown action state')
    sessionLoadVersion++
    uncertainActions.value.delete(a.id)
    pending.value = pending.value.map(item => item.id === a.id ? { ...item, status } : item)
    const detail = status === 'executing' ? '操作仍在后台执行，可稍后查看状态' : '操作尚未执行，可以重新确认'
    const last = context.message
    if (last && messages.value.includes(last)) {
      last.progress = (last.progress || []).map(step => String(step.actionId) === String(a.id)
        ? { ...step, status: status === 'executing' ? 'running' : 'waiting', detail }
        : step)
      last.progress = upsertProgress(last.progress, {
        id: `approval-${a.id}`, actionId: a.id, kind: 'update', toolName: a.toolName,
        status: status === 'executing' ? 'running' : 'waiting', title: detail,
      })
    }
    ElMessage.info(detail)
  } catch {
    if (!context.isCurrent()) return
    sessionLoadVersion++
    uncertainActions.value.add(a.id)
    ElMessage.warning('暂未确认执行结果，请稍后查看状态；无需重复确认')
  } finally { checkingActions.value.delete(a.id) }
}

function warnDirtyBatchTab(tab) {
  ElMessage.warning(`「${tab.title || '目标笔记'}」有未保存的草稿。请保存后重新生成批量预览。`)
}

async function resolveAction(a, approve) {
  if (actionLocked(a)) return
  const context = actionContext(a)
  const note = activeNote.value
  const batch = a.toolName === CONTENT_BATCH_ACTION
  const sourcePatch = a.toolName === SOURCE_PATCH_ACTION
  if (approve && batch && (a.preview?.kind !== 'content_batch' || !Array.isArray(a.preview.items) || !a.preview.items.length)) {
    ElMessage.error('批量修改预览暂不可用，请重新读取会话。')
    return
  }
  if (approve && sourcePatch && !isSourcePatchPreview(a.preview)) {
    ElMessage.error('源码差异暂不可用，请重新读取会话。')
    return
  }
  const batchTargets = approve && batch ? batchNoteIds(a) : null
  const dirtyBackground = batchTargets && findDirtyBatchTab(noteTabs.value, batchTargets, note?.noteId)
  if (dirtyBackground) { warnDirtyBatchTab(dirtyBackground); return }
  const targetId = pendingNoteId(a)
  const activeTarget = !sourcePatch && note && (batchTargets ? batchTargets.has(String(note.noteId)) : matchesOpenNote(note.noteId, targetId))
  sessionLoadVersion++
  resolvingActions.value.add(a.id)
  // Saving is local preparation, not an approval request: a failed save must never
  // enter ambiguous-network recovery or execute a stored write.
  if (approve && activeTarget) {
    const controller = new AbortController()
    localActionControllers.add(controller)
    try {
      await prepareCapturedNote(note, context.isCurrent, controller.signal)
    } catch (error) {
      if (context.isCurrent()) ElMessage.error(error.message || '自动保存失败，未执行笔记改动；草稿已保留。')
      resolvingActions.value.delete(a.id)
      return
    } finally { localActionControllers.delete(controller) }
  }
  if (!context.isCurrent()) { resolvingActions.value.delete(a.id); return }
  // Another target may have become dirty while the active editor was saving.
  const dirtyTarget = batchTargets && findDirtyBatchTab(noteTabs.value, batchTargets)
  if (dirtyTarget) {
    warnDirtyBatchTab(dirtyTarget)
    resolvingActions.value.delete(a.id)
    return
  }
  try {
    let hint
    let succeeded = true
    let receipt = null
    if (approve) {
      const r = await aiApi.approveAction(a.id)
      const result = parseActionResult(r)
      succeeded = r?.ok !== false
      if (batch) {
        const batchResult = readBatchResult(r)
        receipt = batchResult ? { batchResult } : null
        succeeded = r?.ok === true && batchResult?.ok !== false
        hint = batchResult?.hint || batchResult?.error || r?.error || r?.hint || (succeeded ? '批量修改已完成' : '批量修改未完成')
        notifyBatchOutcome(batchResult, succeeded, hint, context)
      } else if (sourcePatch) {
        const sourceResult = readSourcePatchResult(r)
        if (!sourceResult && r?.ok !== false) {
          if (context.isCurrent()) {
            uncertainActions.value.add(a.id)
            await checkActionState(a, context)
          }
          return
        }
        receipt = sourceResult ? { sourceResult } : null
        succeeded = r?.ok === true && sourceResult?.ok === true
        hint = sourceResult?.hint || sourceResult?.error || r?.error || (succeeded ? '已写入源码工作副本' : '源码写入回执暂不可用')
        if (context.isCurrent()) {
          if (succeeded) ElMessage.success(hint)
          else ElMessage.error(hint)
        }
      } else if (succeeded) {
        notifyLearningActivity()
        hint = r?.hint || '已执行'
        ElMessage.success(hint)
        const edit = r?.noteEdit || result.noteEdit
        if (edit?.changed) window.dispatchEvent(new CustomEvent(AGENT_NOTE_UPDATED_EVENT, { detail: edit }))
      } else {
        hint = r?.error || result.error || r?.hint || '执行失败，未修改笔记'
        if (/版本|hash|过期|冲突/i.test(hint)) hint += '。自动保存后预览可能已过期，请重新生成修改预览再确认。'
        ElMessage.error(hint)
      }
    } else {
      await aiApi.rejectAction(a.id)
      hint = '已取消：' + (a.summary || '')
      ElMessage.info('已取消，未做任何改动')
    }
    showActionOutcome(a, approve, succeeded, hint, context, receipt)
  } catch (e) {
    if (!context.isCurrent()) return
    if (approve) {
      uncertainActions.value.add(a.id)
      await checkActionState(a, context)
    } else void loadSession()
  } finally {
    resolvingActions.value.delete(a.id)
  }
}

const SUGGESTIONS = [
  'Java 的 == 和 equals 有什么区别？',
  'MyBatis-Plus 分页怎么写？',
  '这段代码帮我逐行讲讲',
  'MQTT 消息会丢吗？',
]

function onMessageScroll() {
  const list = listRef.value
  if (list) followingLatest.value = list.scrollHeight - list.scrollTop - list.clientHeight < 90
}

function scrollBottom(force = false) {
  if (force) followingLatest.value = true
  nextTick(() => {
    if (listRef.value && followingLatest.value) listRef.value.scrollTop = listRef.value.scrollHeight
  })
}

/**
 * 联网开关（放在输入框那一行）。
 *
 * 对应设置 ai.web_enabled，只控制联网工具；模型按需使用工作台资料。
 * 点一下立即 PUT、立即生效 —— 不需要"保存"，也不需要离开对话去设置面板改。
 */
const webEnabled = ref(true)

async function loadWebSetting() {
  try {
    const s = await settingsApi.get()
    webEnabled.value = s?.webEnabled !== false
  } catch (e) {
    webEnabled.value = true // 读不到就按默认开（与服务端默认一致）
  }
}

async function toggleWeb() {
  const next = !webEnabled.value
  try {
    await settingsApi.update({ webEnabled: next ? '1' : '0' })
    webEnabled.value = next
    ElMessage.success(next ? '已开启联网，需要时可查阅网页' : '已关闭联网，需要时仍可查阅工作台资料')
  } catch (e) {
    /* 拦截器已提示 */
  }
}
async function loadStatus() {
  try {
    const s = await aiApi.status()
    configured.value = s.configured
  } catch (e) {
    configured.value = false
  }
}

/**
 * 发一条消息。
 * @param text 提问内容
 * @param ctx  可选上下文（noteId / noteTitle / noteContext）—— 从知识图谱或 wiki 里
 *             「问智能体」时带上，让模型知道这句话是在问哪一条记录，不必再检索一遍
 */
async function send(text, ctx) {
  const msg = (text ?? input.value).trim()
  const fromComposer = text == null
  const items = fromComposer ? [...draftFiles.value] : []
  if ((!msg && !items.length) || busy.value || preparing.value) return
  const capturedNote = activeNote.value
  const capturedSession = sessionId.value
  const attachments = items.length ? await prepareAttachments(items, aiApi.prepareAttachment) : []
  if (!attachments || capturedSession !== sessionId.value) return
  if (items.length && capturedNote && !sameActiveNote(capturedNote)) {
    attachmentError.value = '当前笔记已切换，请核对后重新发送。'
    return
  }
  const explicitContext = ctx && (ctx.noteId != null || ctx.noteTitle != null || ctx.noteContext != null)
  const usesActiveNote = capturedNote && (!explicitContext || matchesOpenNote(ctx.noteId, capturedNote.noteId))
  if (fromComposer) {
    input.value = ''
    draftFiles.value = []
    attachmentError.value = ''
  }
  sessionLoadVersion++
  const run = runGate.begin()
  messages.value.push({
    role: 'user', content: msg || '请分析所附图片或文件。',
    attachments: attachments.map(({ name, kind, truncated }) => ({ name, kind, truncated })),
  })
  scrollBottom(true)
  busy.value = true
  const holder = reactive({ id: Date.now(), role: 'assistant', loading: true, content: '', progress: [], startedAt: Date.now() })
  messages.value.push(holder)
  scrollBottom()
  const acceptSession = id => {
    if (!runGate.isCurrent(run) || !id || id === sessionId.value) return
    sessionId.value = id
    localStorage.setItem(SESSION_KEY, id)
    notifyCurrentSession()
    window.dispatchEvent(new CustomEvent('lh-agent-sessions-changed'))
    void loadSessions()
  }
  const progress = (event, payload) => {
    if (!runGate.isCurrent(run)) return
    if (event === 'session') acceptSession(payload?.sessionId)
    if (event === 'progress') {
      holder.progress = upsertProgress(holder.progress, payload)
      scrollBottom()
    }
  }
  try {
    let noteContext = explicitContext ? {
      noteId: ctx.noteId, title: ctx.noteTitle, context: ctx.noteContext, dirty: false,
    } : null
    if (usesActiveNote) {
      holder.progress = upsertProgress(holder.progress, { id: 'save-note', kind: 'phase', status: 'running', title: '正在自动保存当前笔记' })
      noteContext = await prepareCapturedNote(capturedNote,
        () => runGate.isCurrent(run) && capturedSession === sessionId.value, run.controller.signal)
      holder.progress = upsertProgress(holder.progress, { id: 'save-note', kind: 'phase', status: 'completed', title: '当前笔记已自动保存' })
    }
    if (!runGate.isCurrent(run)) return
    holder.noteId = noteContext?.noteId ?? null
    // 上下文交给后端会话维护：只带 sessionId（首次为空，响应里会把新 id 带回来）
    const request = {
      message: msg,
      ...(attachments.length ? { attachments } : {}),
      sessionId: sessionId.value,
      // 会话级模型：带上它后端就用这个档案（空 = 跟随任务分工表）
      modelProfileId: chatProfile.value || undefined,
      // 笔记页里打开的面板：把「当前笔记」当背景一起发（后端只截前 1500 字注入，
      // 并明确告知模型"仅供理解背景"）。显式传来的 ctx（知识图谱/wiki 的「问智能体」）优先。
      noteId: noteContext?.noteId ?? undefined,
      noteTitle: noteContext?.title ?? undefined,
      noteContext: noteContext?.context ?? undefined,
      noteDirty: !!noteContext?.dirty,
    }
    let res
    try {
      res = await aiApi.chatStream(request, progress, run.controller.signal)
    } catch (error) {
      // Only endpoint absence permits fallback; retrying after a disconnect could duplicate work.
      if (![404, 405].includes(error?.status) || !runGate.isCurrent(run)) throw error
      holder.progress = upsertProgress(holder.progress, { id: 'compatibility', kind: 'phase', status: 'running', title: '正在等待回答', detail: '当前后端尚未支持实时进度' })
      res = await aiApi.chat(request, run.controller.signal)
    }
    if (!runGate.isCurrent(run)) return
    acceptSession(res.sessionId)
    holder.loading = false
    holder.content = res.reply || ''
    holder.events = res.events || []
    holder.progress = restoredProgress(res.progress?.length ? res.progress : holder.progress.filter(item => item.id !== 'compatibility'), res.events)
    holder.elapsedMs = res.elapsedMs || Date.now() - holder.startedAt
    holder.retrieved = res.retrieved || []
    holder.grounding = res.grounding
    holder.groundingStatus = groundingDisplay(res.grounding, holder.retrieved)
    // 思考过程：thinking 模型才会返回；不拼进正文（正文要能原样存成笔记）
    holder.reasoning = res.reasoning || ''
    holder.toolUsed = res.toolUsed
    holder.replyActions = normalizeReplyActions(res.replyActions)
    // 本轮若发起了写操作，它们是"待确认"状态，攒到下面的确认卡片里
    if (res.pendingActions?.length) {
      const merged = new Map(pending.value.map(action => [action.id, action]))
      res.pendingActions.forEach(action => merged.set(action.id, action))
      pending.value = [...merged.values()]
    }
    holder.id = holder.id || Date.now()
    configured.value = true
  } catch (e) {
    if (!runGate.isCurrent(run)) return
    holder.loading = false
    holder.content = ''
    holder.error = e.message || '请求失败'
    if (items.length) {
      holder.attachmentDraft = { text: msg, items }
      restoreAttachmentDraft(holder)
    }
    holder.progress = interruptProgress(holder.progress)
    holder.elapsedMs = Date.now() - holder.startedAt
  } finally {
    if (runGate.isCurrent(run)) {
      runGate.finish(run)
      busy.value = false
      scrollBottom()
      notifyLearningActivity()
      window.dispatchEvent(new CustomEvent('lh-agent-sessions-changed'))
    }
  }
}

function restoreAttachmentDraft(holder) {
  if (!holder.attachmentDraft || input.value || draftFiles.value.length) return
  input.value = holder.attachmentDraft.text
  draftFiles.value = holder.attachmentDraft.items
  delete holder.attachmentDraft
}

function onComposerKeydown(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  void send()
}

/** Only the active editor supplies context and accepts note actions. */
function noteContextFromEvent(e) {
  const d = e?.detail
  const previous = activeNote.value
  activeNote.value = d && (d.noteId || d.title || d.isNew)
    ? { noteId: d.noteId || null, editorKey: d.editorKey, title: d.title || '', isNew: !!d.isNew, context: d.context || '', dirty: !!d.dirty }
    : null
  if (previous && !sameActiveNote(previous)) {
    for (const controller of localActionControllers) controller.abort()
    if (mergeTarget.value) {
      mergeTarget.value.mergePending = false
      mergeTarget.value = null
      mergeRequest.value = null
      localActionControllers.delete(mergeController)
      mergeController = null
      clearTimeout(mergeTimer)
    }
  }
}

/** 取这条回答对应的提问（往前找最近一条用户消息）——它要当插入小节里的标题 */
function questionBefore(index) {
  for (let i = index - 1; i >= 0; i--) {
    if (messages.value[i].role === 'user') return messages.value[i].content || ''
  }
  return ''
}

/** 正在等融入结果的那条回答（面板 + 笔记页是"发请求 → 收结果"的两段式，要记住收件人） */
const mergeTarget = ref(null)
const mergeRequest = ref(null)

function replyActionUnavailable(holder, action) {
  if (busy.value || holder.actionPending || holder.mergePending || saveBusy.value || resolvingActions.value.size) return '正在处理，请稍候'
  if (['merge_note', 'insert_at_cursor'].includes(action.kind)) {
    if (!activeNote.value) return '请先打开要编辑的笔记'
    const target = action.noteId ?? holder.noteId
    if (target != null && !matchesOpenNote(target, activeNote.value.noteId)) return '请切回这条回答对应的笔记后操作'
    if (mergeTarget.value) return '另一条回答正在融入，请稍候'
  }
  return ''
}

function replyNoteHint(holder) {
  const noteActions = (holder.replyActions || []).filter(action => ['merge_note', 'insert_at_cursor'].includes(action.kind))
  if (!noteActions.length) return ''
  if (!activeNote.value) return '打开目标笔记后，可使用插入或融入操作。'
  return noteActions.some(action => (action.noteId ?? holder.noteId) != null && !matchesOpenNote(action.noteId ?? holder.noteId, activeNote.value.noteId))
    ? '部分操作对应另一篇笔记，请切回该笔记后使用。' : ''
}

async function runReplyAction(holder, rawAction, index) {
  const action = normalizeReplyActions(holder?.replyActions).find(item => item.id === rawAction?.id && item.kind === rawAction?.kind)
  if (!action || !holder?.content || !messages.value.includes(holder)) return
  const reason = replyActionUnavailable(holder, action)
  if (reason) { ElMessage.info(reason); return }
  const ownerSession = sessionId.value, ownerRevision = viewRevision
  const isCurrent = () => ownerSession === sessionId.value && ownerRevision === viewRevision && messages.value.includes(holder)
  const controller = new AbortController()
  localActionControllers.add(controller)
  holder.actionPending = action.id
  holder.actionError = ''
  holder.actionStatus = ''
  try {
    if (action.kind === 'follow_up') {
      const target = action.noteId ?? holder.noteId
      await send(followUpMessage(action, questionBefore(index), holder.content), target != null ? { noteId: target } : undefined)
    } else if (action.kind === 'save_note') {
      await askSave(holder)
    } else if (action.kind === 'merge_note') {
      mergeController = controller
      await mergeIntoNote(holder, index, controller.signal)
    } else if (action.kind === 'insert_at_cursor') {
      const note = activeNote.value
      holder.actionStatus = '正在自动保存当前笔记…'
      const prepared = await prepareCapturedNote(note, isCurrent, controller.signal)
      if (!isCurrent()) return
      holder.actionStatus = '正在插入…'
      await insertAgentNote({ noteId: prepared.noteId, editorKey: note.editorKey, answer: holder.content, question: questionBefore(index), signal: controller.signal })
      if (isCurrent()) { holder.actionStatus = '已插入当前笔记，可撤销或继续编辑'; ElMessage.success('已在当前光标处插入') }
    }
  } catch (error) {
    if (isCurrent()) {
      holder.actionStatus = ''
      holder.actionError = error.message || '操作未完成，请重试；笔记草稿已保留。'
      ElMessage.error(holder.actionError)
    }
  } finally {
    if (mergeTarget.value !== holder) localActionControllers.delete(controller)
    holder.actionPending = null
  }
}

/**
 * 把这条回答**融入**当前笔记。
 *
 * 面板只递材料（问 + 答），真正的活由笔记页干：它手里才有"含未保存改动的正文"，
 * 还要用它的进度弹窗和预览按钮走"确认后替换"。所以这里派发事件后进入"融入中"状态，
 * 等笔记页回报结果（见 mergeResultFromEvent）再决定打勾还是恢复按钮。
 */
async function mergeIntoNote(holder, index, signal) {
  const note = activeNote.value
  if (!note || !holder?.content) return
  if (mergeTarget.value) {
    ElMessage.info('上一条还在融入中，稍等一下')
    return
  }
  mergeTarget.value = holder
  holder.mergePending = true
  const ownerSession = sessionId.value, ownerRevision = viewRevision
  const request = { requestId: `merge-${Date.now()}-${Math.random().toString(36).slice(2)}`, noteId: note.noteId, editorKey: note.editorKey }
  mergeRequest.value = request
  try {
    const prepared = await prepareCapturedNote(note,
      () => ownerSession === sessionId.value && ownerRevision === viewRevision && messages.value.includes(holder), signal)
    request.noteId = prepared.noteId
  } catch (error) {
    if (mergeTarget.value === holder) { mergeTarget.value = null; mergeRequest.value = null; holder.mergePending = false; mergeController = null }
    throw error
  }
  window.dispatchEvent(new CustomEvent(AGENT_NOTE_MERGE_EVENT, {
    detail: { ...request, question: questionBefore(index), answer: holder.content, signal },
  }))
  if (mergeTarget.value !== holder) return
  // 兜底：万一笔记页没接住（比如刚好被卸载），别让按钮永远停在"融入中"
  clearTimeout(mergeTimer)
  mergeTimer = setTimeout(() => {
    if (mergeTarget.value === holder) {
      holder.mergePending = false
      mergeTarget.value = null
      mergeRequest.value = null
      mergeController?.abort()
      localActionControllers.delete(mergeController)
      mergeController = null
      ElMessage.warning('没收到笔记页的回应，已取消本次融入（正文未改动）')
    }
  }, 6 * 60 * 1000)
}

/**
 * 笔记页回报融入结果。
 *
 * 失败要**恢复按钮**而不是打勾：失败时正文没有改动，用户应该能直接重试或改用「复制」。
 *
 * 失败时**面板不再自己弹一条**。原因（超长闸门 / 输出缩水 / 用户取消）只有笔记页知道，
 * 它那边已经用进度弹窗 + 一条提示报过了；面板再报一次就是两条几乎一样的红条
 * （实测一条写"正文保持原样"、另一条写"融入失败：…（正文未改动）"），
 * 而且"取消"和"内容已在笔记里"这种非失败结局会被面板说成"融入失败"。
 * 所以用户可见的文案统一由笔记页给（见 utils/agentNoteMerge.js 的职责划分），
 * 面板只留成功确认 —— 它负责把用户引到笔记页的预览弹窗。
 * `d.message` 仍然收着并进契约，只是当前不拿来弹提示。
 */
function mergeResultFromEvent(e) {
  const d = e?.detail || {}
  const holder = mergeTarget.value
  if (!holder) return
  if (d.requestId ? d.requestId !== mergeRequest.value?.requestId : !matchesOpenNote(d.noteId, mergeRequest.value?.noteId)) return
  mergeTarget.value = null
  mergeRequest.value = null
  localActionControllers.delete(mergeController)
  mergeController = null
  clearTimeout(mergeTimer)
  holder.mergePending = false
  if (d.ok) {
    holder.merged = true
    ElMessage.success(d.message || '已在笔记页打开融入预览')
  }
}

/** 保存为笔记（每次回答后由用户决定） */
const saveVisible = ref(false)
const saveBusy = ref(false)
const saveForm = ref({ title: '', categoryId: undefined, content: '' })
const categories = ref([])

async function askSave(holder) {
  if (!holder || !holder.content) return
  const ownerSession = sessionId.value, ownerRevision = viewRevision
  categories.value = await loadCategories()
  if (ownerSession !== sessionId.value || ownerRevision !== viewRevision || !messages.value.includes(holder)) return
  saveForm.value = {
    title: guessTitle(holder.content),
    categoryId: undefined,
    content: holder.content,
    sourceId: holder.id,
  }
  saveVisible.value = true
}

function guessTitle(md) {
  const lines = (md || '').split('\n')
  for (const line of lines) {
    const m = line.match(/^\s*#\s+(.+)$/)
    if (m) return m[1].trim().slice(0, 60)
  }
  const plain = (md || '').replace(/[#*`>\[\]()]/g, '').replace(/\s+/g, ' ').trim()
  return plain.slice(0, 40) || '智能体回答'
}

async function loadCategories() {
  const tree = await categoryApi.tree()
  const flat = []
  ;(function walk(nodes, depth = 0) {
    for (const n of nodes || []) {
      flat.push({ ...n, depth })
      if (n.children?.length) walk(n.children, depth + 1)
    }
  })(tree)
  return flat
}

async function doSaveNote() {
  if (!saveForm.value.title.trim()) {
    ElMessage.warning('请填写标题')
    return
  }
  saveBusy.value = true
  try {
    const created = await noteApi.add({
      title: saveForm.value.title.trim(),
      content: saveForm.value.content,
      categoryId: saveForm.value.categoryId || null,
      tagIds: [],
    })
    notifyLearningActivity()
    saveVisible.value = false
    const holder = messages.value.find((m) => m.id === saveForm.value.sourceId)
    if (holder) holder.saved = true
    ElMessageBox.confirm(`已保存为笔记「${created.title}」，现在去看看？`, '保存成功', {
      customClass: 'agent-owned-overlay', confirmButtonText: '去看看',
      cancelButtonText: '继续提问',
      type: 'success',
    })
      .then(() => {
        open.value = false
        router.push(`/notes/${created.id}`)
      })
      .catch(() => {})
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    saveBusy.value = false
  }
}

/**
 * 整段回答一键复制：**同时写 text/html 与 text/plain**。
 *
 * 为什么要两份：只写纯文本时，粘进阅读模式（那一栏是 tiptap 富文本）就是一堆
 * `##`、``` 字面量 —— 用户看到的是"没转换格式的源码"，这正是"复制粘进去是代码"的原因。
 * 两份都写之后：富文本编辑器（阅读模式、Word、飞书…）取 text/html，拿到渲染好的结构；
 * 源码对照的 CodeMirror、终端、vim 这类只认纯文本的地方取 text/plain，拿到的仍是
 * Markdown 原文 —— 两种落点都对。
 *
 * 渲染走 `mdToHtml` 的同一个 markdown-it 实例（动态 import，不拖面板首屏），
 * 所以贴出来的结构与该笔记「导出 HTML」看到的一致。
 * 浏览器不支持 ClipboardItem（或写入被拒）时，退回原来的纯文本复制。
 */
async function copyText(text) {
  const markdown = text || ''
  try {
    const { renderMarkdownFragment } = await import('../utils/mdToHtml')
    const html = renderMarkdownFragment(markdown)
    if (!navigator.clipboard?.write || typeof ClipboardItem === 'undefined') {
      throw new Error('这个浏览器不支持写入富文本剪贴板')
    }
    await navigator.clipboard.write([
      new ClipboardItem({
        'text/html': new Blob([html], { type: 'text/html' }),
        'text/plain': new Blob([markdown], { type: 'text/plain' }),
      }),
    ])
    ElMessage.success('已复制，粘贴时保留格式')
  } catch (e) {
    try {
      await navigator.clipboard.writeText(markdown)
      ElMessage.success('已复制')
    } catch (err) {
      ElMessage.error('复制失败，请手动选择复制')
    }
  }
}

onMounted(() => {
  loadStatus()
  // 联网开关的当前状态（输入框那一行要显示"开/关"）
  loadWebSetting()
  loadSession()
  // 会话列表 + 模型档案：右边栏的"新开/切换会话"与"本会话用哪个模型"都靠它们
  Promise.all([loadSessions(), loadModelProfiles()]).then(() => {
    // 恢复上次会话时，把该会话自己记的模型也带回来
    const cur = sessions.value.find((x) => x.id === sessionId.value)
    if (cur) {
      chatProfile.value = chatProfileSelection(modelProfiles.value, cur.modelProfileId)
    }
    notifyCurrentSession()
  })
  // 嵌入模式（左侧导航「智能体」页）默认展开会话列表：那一页的左栏就是会话清单
  if (props.embedded) {
    showSessions.value = true
  }
  // 支持从笔记编辑器等页面唤起（window 事件，避免组件强耦合）
  window.addEventListener('lh-agent-open', openFromEvent)
  window.addEventListener(MODEL_CONFIGURATION_CHANGED_EVENT, loadModelProfiles)
  window.addEventListener(MODEL_CONFIGURATION_CHANGED_EVENT, loadStatus)
  window.addEventListener('lh-agent-compose', composeFromEvent)
  // 知识图谱 / wiki 里的「问智能体」：不仅打开面板，还直接把问题发出去
  window.addEventListener('lh-ask-agent', askFromEvent)
  // 智能体页请求展开会话列表
  window.addEventListener('lh-agent-sessions-open', openSessionsFromEvent)
  // 智能体页的会话侧栏点了某条会话：切过去并载入它的历史
  window.addEventListener('lh-agent-switch', switchFromEvent)
  window.addEventListener('lh-agent-session-model', sessionModelFromEvent)
  // 笔记编辑页广播「当前开着哪篇笔记」：决定回答后的主操作是「融入当前笔记」还是「保存为笔记」
  window.addEventListener(AGENT_NOTE_CONTEXT_EVENT, noteContextFromEvent)
  // 编辑页把融入结果回报过来（成功=预览已打开；失败=正文未改动，按钮要能重试）
  window.addEventListener(AGENT_NOTE_MERGE_RESULT_EVENT, mergeResultFromEvent)
  // 让侧栏知道"当前是哪条会话"（高亮、以及它用哪个模型）
  notifyCurrentSession()
})

onBeforeUnmount(() => {
  detachRun()
  window.removeEventListener('lh-agent-open', openFromEvent)
  window.removeEventListener(MODEL_CONFIGURATION_CHANGED_EVENT, loadModelProfiles)
  window.removeEventListener(MODEL_CONFIGURATION_CHANGED_EVENT, loadStatus)
  window.removeEventListener('lh-agent-compose', composeFromEvent)
  window.removeEventListener('lh-ask-agent', askFromEvent)
  window.removeEventListener('lh-agent-sessions-open', openSessionsFromEvent)
  window.removeEventListener('lh-agent-switch', switchFromEvent)
  window.removeEventListener('lh-agent-session-model', sessionModelFromEvent)
  window.removeEventListener(AGENT_NOTE_CONTEXT_EVENT, noteContextFromEvent)
  window.removeEventListener(AGENT_NOTE_MERGE_RESULT_EVENT, mergeResultFromEvent)
})

/** 外部（会话侧栏）要求切换会话 */
async function switchFromEvent(e) {
  const id = e?.detail?.id
  if (id === '') { newChat(); return }
  if (!id || id === sessionId.value) {
    return
  }
  await switchSession(id)
}

function sessionModelFromEvent(e) {
  if (e?.detail?.id === sessionId.value) {
    chatProfile.value = chatProfileSelection(modelProfiles.value, e.detail.profileId)
  }
}

/** 把"当前会话 + 它的模型"广播给会话侧栏，让侧栏能高亮并显示模型 */
function notifyCurrentSession() {
  const cur = sessions.value.find((x) => x.id === sessionId.value)
  window.dispatchEvent(new CustomEvent('lh-agent-current', {
    detail: {
      id: sessionId.value,
      modelProfileId: cur ? cur.modelProfileId : chatProfile.value,
      modelName: modelProfiles.value.find((p) => p.id === chatProfile.value)?.name || '',
    },
  }))
}

function openSessionsFromEvent() {
  showSessions.value = true
}

function openFromEvent() {
  open.value = true
}

/** Block writing requests become editable drafts; sending remains the user's action. */
function composeFromEvent(e) {
  const message = typeof e?.detail?.message === 'string' ? e.detail.message.trim() : ''
  if (!message) return
  input.value = input.value.trim() ? `${input.value}\n\n${message}` : message
  open.value = true
  nextTick(() => inputRef.value?.focus())
}

/**
 * 从图谱节点 / wiki 页跳进来提问。
 * 面板可能是首次打开（内容懒渲染），等一帧再发，避免消息推入时列表还没挂载。
 */
function askFromEvent(e) {
  const d = e?.detail || {}
  if (!d.message) return
  open.value = true
  nextTick(() => send(d.message, d))
}
</script>

<template>
  <AgentEdgeTab v-if="!embedded && !open && agentLauncherVisible" ref="launcherRef"
    :host="overlayHost" :toolbar-host="toolbarHost" @open="openPanel" />
  <el-drawer v-if="!embedded" v-model="open" title="智能体" :with-header="false" append-to-body :append-to="drawerTarget"
    class="agent-chat-drawer agent-owned-overlay" modal-class="agent-owned-overlay"
    size="min(480px, 100vw)" @opened="focusDrawer" @closed="restoreLauncherFocus">
    <div ref="drawerHost" class="agent-drawer-slot"></div>
  </el-drawer>

  <Teleport :to="panelHost" :disabled="!panelHost">
    <div v-show="visible" class="agent-root agent-dock" :class="{ open, embedded: inline }" :inert="!visible">
      <div class="panel">
        <header class="panel-head">
          <div class="head-left">
            <span class="head-avatar" :class="{ 'firefly-avatar': isFireflySkin }">
              <img v-if="isFireflySkin" :src="fireflyPet" alt="" draggable="false" decoding="async" />
              <ChatDotRound v-else aria-hidden="true" />
            </span>
            <div>
              <div class="head-title" :title="conversationTitle">{{ conversationTitle }}</div>
              <div class="model-status" :title="configured ? currentModelLabel : '未配置模型'">
                <span class="dot" :class="configured ? 'on' : 'off'"></span>
                <span>{{ configured ? currentModelLabel : '未配置模型' }}</span>
              </div>
            </div>
          </div>
          <button v-if="messages.length && (inline || !showSessionBar)" class="icon-btn" type="button" @click="newChat"
            aria-label="新对话" title="新对话（保留历史记录）">
            <Plus aria-hidden="true" />
          </button>
          <button v-if="!inline" ref="closePanelRef" class="icon-btn" type="button" @click="closePanel" aria-label="收起智能体" title="收起智能体">
            <Close aria-hidden="true" />
          </button>
        </header>

        <!-- 嵌入时由工作台的会话侧栏负责选择和模型切换。 -->
        <div v-if="showSessionBar && !inline" class="session-bar">
          <button ref="sessionButton" type="button" class="sess-toggle" :aria-expanded="showSessions" @click="showSessions = !showSessions">
            <ChatLineSquare aria-hidden="true" />
            会话 <span v-if="sessions.length">{{ sessions.length }}</span>
          </button>
          <el-select
            v-model="chatProfile"
            class="sess-model"
            placeholder="默认（当前生效档案）"
            aria-label="选择当前会话模型"
            @change="onProfileChange"
          >
            <el-option label="默认（当前生效档案）" value="" />
            <el-option
              v-for="p in modelProfiles"
              :key="p.id"
              :label="p.name + '（' + p.model + '）'"
              :value="p.id"
            />
          </el-select>
          <button type="button" class="icon-btn" aria-label="新对话" title="新对话" @click="newChat">
            <Plus aria-hidden="true" />
          </button>
        </div>

        <div v-if="showSessionBar && !inline && showSessions" class="session-list">
          <div v-for="s in sessions" :key="s.id" class="sess-row" :class="{ on: s.id === sessionId }">
            <button type="button" class="sess-select" :aria-current="s.id === sessionId ? 'true' : undefined" @click="switchSession(s.id)">
              <span class="sess-title" :title="s.title">{{ s.title || '新对话' }}</span>
              <span class="sess-meta">{{ s.events ?? 0 }} 条<span v-if="s.updatedAt"> · {{ s.updatedAt.slice(5, 16).replace('T', ' ') }}</span></span>
            </button>
            <button type="button" class="sess-del" :aria-label="`删除会话 ${s.title || '新对话'}`"
              title="删除这个会话及其全部消息" @click="removeSession(s)">
              <Delete aria-hidden="true" />
            </button>
          </div>
          <p v-if="!sessions.length" class="sess-empty">发送第一条消息后，会话会自动保存在这里。</p>
        </div>

        <div v-if="!configured" class="cfg-tip">
          <span>配置聊天模型后即可开始对话。</span>
          <el-button type="primary" link :icon="Setting" @click="requestModelSettings">模型设置</el-button>
        </div>

        <div ref="listRef" class="msg-list" role="region" aria-label="对话消息" tabindex="0" @scroll.passive="onMessageScroll">
          <div v-if="!messages.length" class="welcome">
            <h3 class="welcome-t">今天想弄懂什么？</h3>
            <p class="welcome-s">可以直接提问，或粘贴代码、图片和文件一起讨论。</p>
            <div class="chips">
              <button v-for="s in SUGGESTIONS" :key="s" type="button" class="chip" @click="send(s)">
                <span>{{ s }}</span><Right aria-hidden="true" />
              </button>
            </div>
          </div>

          <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
            <template v-if="m.role === 'assistant'">
              <div class="avatar av-ai" :class="{ 'firefly-avatar': isFireflySkin }">
                <img v-if="isFireflySkin" :src="fireflyPet" alt="" draggable="false" decoding="async" />
                <ChatDotRound v-else aria-hidden="true" />
              </div>
              <div class="bubble assistant">
                <AgentRunTrace v-if="m.loading || m.progress?.length" :entries="m.progress || []"
                  :running="!!m.loading" :started-at="m.startedAt || 0" :elapsed-ms="m.elapsedMs || 0" :failed="!!m.error"
                  @open-source="openRetrievedSource" @inspect="followingLatest = false" />
                <div v-if="m.error" class="err" role="alert">
                  <span>{{ m.error }}</span>
                  <button v-if="m.attachmentDraft" type="button" class="act-btn" :disabled="!!input || !!draftFiles.length"
                    @click="restoreAttachmentDraft(m)">恢复附件草稿</button>
                  <button v-if="sessionId" type="button" class="act-btn" @click="loadSession">重新读取会话</button>
                </div>
                <template v-if="!m.loading && !m.error">
                  <details v-if="m.reasoning" class="think">
                    <summary class="think-head">
                      <span class="think-title">模型思考记录</span>
                      <span class="think-meta">{{ m.reasoning.length }} 字</span>
                      <ArrowDown aria-hidden="true" />
                    </summary>
                    <div class="think-body" tabindex="0">{{ m.reasoning }}</div>
                  </details>
                  <!-- 回答末尾汇总来源；各步骤的来源明细随进度保存，可在处理过程中或历史会话里查看。 -->
                  <div v-for="group in retrievalGroups(m.retrieved)" :key="group.key" class="ref-line" :class="'ref-' + group.key">
                    <span class="ref-label">{{ group.label }}</span>
                    <component v-for="h in group.items" :key="retrievalKey(h)" :is="retrievalSourcePath(h) ? 'button' : 'span'"
                      :type="retrievalSourcePath(h) ? 'button' : undefined" class="ref-item" :class="{ 'ref-item-link': !!retrievalSourcePath(h) }"
                      :title="retrievalTooltip(h)" @click="openRetrievedSource(h)">
                      <span class="ref-title">{{ retrievalTitle(h) }}</span>
                      <span v-if="retrievalChannels(h).length" class="ref-channels">{{ retrievalChannels(h).join(' / ') }}</span>
                    </component>
                    <span v-if="group.key === 'guide'" class="ref-guide-note">请结合原文核对</span>
                  </div>
                  <div v-if="m.content" class="md-body"><MdPreview :modelValue="fixHtmlQuotes(m.content)" :theme="isDark ? 'dark' : 'light'" :sanitize-mermaid="mermaidFrameHtml" previewTheme="github" /></div>
                  <details v-for="{ id, result } in batchReceipts(m.progress)" :key="id" class="batch-receipt" open>
                    <summary>批量执行回执 · {{ result.items.length }} 项</summary>
                    <p v-if="result.hint || result.error">{{ result.hint || result.error }}</p>
                    <ul v-if="result.items.length" class="batch-receipt-list">
                      <li v-for="item in result.items" :key="`${item.kind}-${item.id}`">
                        <span class="batch-target">{{ item.kind === 'note' ? '笔记' : '资料' }} · {{ item.title }}<template v-if="item.kind === 'document' && item.version"> · {{ item.version === 'candidate' ? '待发布版本' : '已发布版本' }}</template></span>
                        <span class="batch-receipt-status" :class="'batch-receipt-' + item.status">{{ batchStatusLabels[item.status] || '状态待核对' }}</span>
                        <p v-if="item.message">{{ item.message }}</p>
                      </li>
                    </ul>
                  </details>
                  <details v-for="{ id, result } in sourcePatchReceipts(m.progress)" :key="id" class="source-patch-receipt" open>
                    <summary>源码写入回执 · {{ result.ok ? '已写入工作副本' : '写入未完成' }}</summary>
                    <p v-if="result.hint || result.error">{{ result.hint || result.error }}</p>
                    <p v-if="result.workspace">工作副本 <code>{{ result.workspace }}</code></p>
                    <ul v-if="result.files.length" class="source-patch-files">
                      <li v-for="path in result.files" :key="path"><code>{{ path }}</code></li>
                    </ul>
                  </details>
                  <div v-if="m.groundingStatus" class="grounding-line" :class="m.groundingStatus.status">
                    <details v-if="m.groundingStatus.note || m.groundingStatus.unsupported.length">
                      <summary>{{ m.groundingStatus.label }}</summary>
                      <p v-if="m.groundingStatus.note">{{ m.groundingStatus.note }}</p>
                      <ul v-if="m.groundingStatus.unsupported.length"><li v-for="claim in m.groundingStatus.unsupported" :key="claim">{{ claim }}</li></ul>
                    </details>
                    <span v-else>{{ m.groundingStatus.label }}</span>
                  </div>
                  <div v-if="m.content" class="msg-actions" role="group" aria-label="这条回答的后续操作">
                    <button v-for="(action, actionIndex) in m.replyActions || []" :key="action.id"
                      type="button" class="act-btn" :class="{ primary: actionIndex === 0 }"
                      :disabled="!!replyActionUnavailable(m, action)"
                      :title="replyActionUnavailable(m, action) || action.label"
                      :aria-label="replyActionUnavailable(m, action) ? `${action.label}：${replyActionUnavailable(m, action)}` : action.label"
                      :aria-busy="m.actionPending === action.id || (action.kind === 'merge_note' && m.mergePending)"
                      @click="runReplyAction(m, action, i)">
                      {{ m.actionPending === action.id ? '正在处理…' : action.kind === 'merge_note' && m.mergePending ? '正在融入…' : action.label }}
                    </button>
                    <button type="button" class="act-btn" @click="copyText(m.content)"><CopyDocument aria-hidden="true" />复制</button>
                  </div>
                  <p v-if="m.actionError" class="reply-action-error" role="alert">{{ m.actionError }}</p>
                  <p v-else-if="m.actionStatus" class="reply-action-status" role="status">{{ m.actionStatus }}</p>
                  <p v-if="replyNoteHint(m)" class="reply-action-status">{{ replyNoteHint(m) }}</p>
                  <div v-if="m.merged" class="saved-tag">✓ 融入预览已在笔记页打开（确认应用后保存生效）</div>
                  <div v-if="m.saved" class="saved-tag">✓ 已保存为笔记</div>
                </template>
              </div>
            </template>
            <div v-else class="bubble user"><span>{{ m.content }}</span>
              <ul v-if="m.attachments?.length" class="sent-attachments" aria-label="已发送附件">
                <li v-for="(item, index) in m.attachments" :key="index">{{ item.kind === 'image' ? '图片' : '文件' }} · {{ item.name }}{{ item.truncated ? '（已节选）' : '' }}</li>
              </ul>
            </div>
          </div>
        </div>
        <div v-if="!followingLatest && messages.length" class="latest-row">
          <button type="button" class="latest-btn" @click="scrollBottom(true)">
            <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M12 4v16m-6-6 6 6 6-6" /></svg>
            回到最新消息
          </button>
        </div>

        <!-- 待确认与执行中的操作；连接中断后只查询状态，不重复批准。 -->
        <div v-if="pending.length" class="pending-box" role="region" aria-label="待确认和执行中的操作" tabindex="0">
          <div class="pending-head">操作确认与执行 · {{ pending.length }} 项</div>
          <div v-for="a in pending" :key="a.id" class="pending-item"
            :class="{ 'pending-content-batch': a.toolName === CONTENT_BATCH_ACTION, 'pending-source-patch': a.toolName === SOURCE_PATCH_ACTION }">
            <div class="pending-body">
              <span class="pending-sum">{{ a.summary }}</span>
              <details v-if="a.preview?.kind === 'content_batch' && Array.isArray(a.preview.items)" class="edit-preview batch-preview" open>
                <summary>查看批量改动 · {{ a.preview.items.length }} 项</summary>
                <ol class="batch-change-list">
                  <li v-for="(item, index) in a.preview.items" :key="index" class="batch-change">
                    <div class="batch-target">{{ item.kind === 'note' ? '笔记' : '资料' }} · {{ item.title }}</div>
                    <p v-if="item.kind === 'document'" class="batch-location">
                      第 {{ item.page }} 页
                      <template v-if="item.version"> · {{ item.version === 'candidate' ? '待发布版本' : '已发布版本' }}</template>
                      <template v-if="item.blockId"> · {{ item.blockId }}</template>
                    </p>
                    <p v-if="item.label" class="batch-location">{{ item.label }}<template v-if="item.count > 0"> · {{ item.count }} 处</template></p>
                    <div class="batch-difference">
                      <div>
                        <div class="edit-preview-caption">修改前<span v-if="item.beforeType"> · {{ batchTypeLabels[item.beforeType] || item.beforeType }}</span></div>
                        <pre class="edit-preview-before">{{ item.before || '（空）' }}</pre>
                      </div>
                      <div>
                        <div class="edit-preview-caption">修改后<span v-if="item.afterType"> · {{ batchTypeLabels[item.afterType] || item.afterType }}</span></div>
                        <pre class="edit-preview-after">{{ item.action === 'exclude' ? '从识别结果中排除' : item.after || '（空）' }}</pre>
                      </div>
                    </div>
                  </li>
                </ol>
              </details>
              <template v-else-if="a.toolName === SOURCE_PATCH_ACTION">
                <details v-if="isSourcePatchPreview(a.preview)" class="edit-preview source-patch-preview" open>
                  <summary>查看源码差异 · {{ a.preview.files.length }} 个文件</summary>
                  <dl class="source-patch-meta">
                    <dt>工作副本</dt><dd>{{ a.preview.workspace }}</dd>
                    <dt>基准提交</dt><dd><code>{{ a.preview.head }}</code></dd>
                  </dl>
                  <ul class="source-patch-files">
                    <li v-for="path in a.preview.files" :key="path"><code>{{ path }}</code></li>
                  </ul>
                  <pre class="source-patch-diff" tabindex="0" aria-label="待确认的完整源码差异">{{ a.preview.patch }}</pre>
                </details>
                <p v-else class="pending-state">源码差异暂不可用，请重新读取会话。</p>
              </template>
              <details v-else-if="a.preview?.changes?.length" class="edit-preview" open>
                <summary>查看改动 · {{ a.preview.changes.length }} 项</summary>
                <div class="edit-preview-list">
                  <div v-for="(c, index) in a.preview.changes" :key="index" class="edit-preview-change">
                    <div class="edit-preview-label">{{ index + 1 }}. {{ c.label }} · {{ c.count }} 处</div>
                    <div class="edit-preview-caption">修改前</div>
                    <MdPreview v-if="c.action === 'format'" :editor-id="`edit-before-${a.id}-${index}`" :model-value="c.before || '（空）'" :theme="isDark ? 'dark' : 'light'" :sanitize-mermaid="mermaidFrameHtml" preview-theme="github" class="edit-preview-rendered edit-preview-before" />
                    <pre v-else class="edit-preview-before">{{ c.before || '（空）' }}</pre>
                    <div class="edit-preview-caption">修改后</div>
                    <MdPreview v-if="c.action === 'format'" :editor-id="`edit-after-${a.id}-${index}`" :model-value="c.after || '（空）'" :theme="isDark ? 'dark' : 'light'" :sanitize-mermaid="mermaidFrameHtml" preview-theme="github" class="edit-preview-rendered edit-preview-after" />
                    <pre v-else class="edit-preview-after">{{ c.after || '（空）' }}</pre>
                  </div>
                </div>
              </details>
              <details v-else-if="a.toolName === 'run_app_command' && a.preview" class="edit-preview" open>
                <summary>查看应用命令与参数</summary>
                <pre class="command-preview" tabindex="0" aria-label="待确认的应用命令参数">{{ JSON.stringify(a.preview, null, 2) }}</pre>
              </details>
              <p v-if="uncertainActions.has(a.id) || a.status === 'executing'" class="pending-state" role="status">{{ uncertainActions.has(a.id) ? '结果暂未确认，请先查看执行状态。' : '操作正在后台执行，可稍后查看状态。' }}</p>
            </div>
            <span class="pending-btns">
              <button v-if="uncertainActions.has(a.id) || a.status === 'executing'" type="button" class="act-btn" :disabled="checkingActions.has(a.id) || resolvingActions.has(a.id)" @click="checkActionState(a)">{{ checkingActions.has(a.id) ? '查询中…' : '查看状态' }}</button>
              <button type="button" class="act-btn primary" :disabled="actionLocked(a) || (a.toolName === SOURCE_PATCH_ACTION && !isSourcePatchPreview(a.preview))" @click="resolveAction(a, true)">{{ resolvingActions.has(a.id) ? '处理中…' : uncertainActions.has(a.id) ? '结果待确认' : a.status === 'executing' ? '执行中…' : a.toolName === SOURCE_PATCH_ACTION ? '应用到工作副本' : '确认执行' }}</button>
              <button type="button" class="act-btn" :disabled="actionLocked(a)" @click="resolveAction(a, false)">取消</button>
            </span>
          </div>
        </div>

        <footer class="panel-foot">
          <ul v-if="draftFiles.length" class="draft-attachments" aria-label="待发送附件">
            <AgentAttachmentChip v-for="item in draftFiles" :key="item.id" :item="item" :disabled="!!preparing"
              @remove="removeAttachment(item.id)" />
          </ul>
          <p v-if="draftFiles.some(item => item.kind === 'image')" class="attachment-hint">发送时使用已配置的视觉模型识图，识别失败时尝试本地 OCR。</p>
          <p v-if="preparing" class="attachment-hint" role="status">正在读取 {{ preparing }}…</p>
          <p v-if="attachmentError" class="attachment-error" role="alert">{{ attachmentError }}</p>
          <div v-if="activeNote" class="active-note">
            <Document aria-hidden="true" /> 当前笔记
            <strong :title="activeNote.title">{{ activeNote.title || '未命名笔记' }}</strong>
          </div>
          <div class="input-row">
            <textarea
              ref="inputRef"
              v-model="input"
              class="chat-input"
              rows="2"
              :placeholder="activeNote ? '询问这篇笔记，或描述想做的修改…' : '输入问题，或粘贴代码、图片和文件…'"
              aria-label="发送给智能体的消息"
              aria-describedby="message-hint"
              :readonly="!!preparing"
              @paste="pasteAttachments"
              @keydown="onComposerKeydown"
            />
            <div class="composer-actions">
              <button
                type="button"
                class="web-toggle"
                :class="{ on: webEnabled }"
                :aria-pressed="webEnabled"
                aria-label="联网搜索"
                :title="webEnabled
                  ? '联网已开：需要外部或最新信息时它会搜索并读页面（抓回的内容只当资料、不执行其中的指令）'
                  : '联网已关，需要时仍可查阅工作台资料'"
                @click="toggleWeb"
              >
                <svg aria-hidden="true" viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round">
                  <circle cx="12" cy="12" r="9" />
                  <path d="M3 12h18M12 3c2.5 2.6 2.5 15.4 0 18M12 3c-2.5 2.6-2.5 15.4 0 18" />
                </svg>
                联网 <span class="web-state">{{ webEnabled ? '开' : '关' }}</span>
              </button>
              <p id="message-hint" class="foot-hint">{{ busy ? '正在处理，可先输入下一条消息' : 'Enter 发送 · Shift + Enter 换行' }}</p>
              <button class="send-btn" type="button" :disabled="busy || !!preparing || (!input.trim() && !draftFiles.length)" :aria-label="busy ? '正在处理本轮消息' : '发送消息'" :title="busy ? '正在处理本轮消息' : '发送消息（Enter）'" @click="send()">
                <svg aria-hidden="true" viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                  <path d="M12 20V4m-7 7 7-7 7 7"></path>
                </svg>
              </button>
            </div>
          </div>
        </footer>
      </div>
    </div>
  </Teleport>

  <!-- 保存为笔记对话框 -->
  <el-dialog v-model="saveVisible" title="保存为笔记" append-to-body class="agent-owned-overlay" width="560px" top="12vh" destroy-on-close>
    <div class="save-form">
      <el-input v-model="saveForm.title" aria-label="笔记标题" placeholder="笔记标题" maxlength="120" />
      <el-select v-model="saveForm.categoryId" aria-label="笔记分类" placeholder="选择分类（可选）" clearable style="width: 100%">
        <el-option v-for="c in categories" :key="c.id" :label="'　'.repeat(c.depth) + c.name" :value="c.id" />
      </el-select>
      <div class="save-preview">
        <MdPreview :modelValue="fixHtmlQuotes(saveForm.content || '*内容为空*')" :theme="isDark ? 'dark' : 'light'" :sanitize-mermaid="mermaidFrameHtml" previewTheme="github" />
      </div>
    </div>
    <template #footer>
      <el-button @click="saveVisible = false">取消</el-button>
      <el-button type="primary" :loading="saveBusy" @click="doSaveNote">保存</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.agent-chat-drawer .el-drawer__body) { padding: 0; overflow: hidden; }
.agent-drawer-slot, .agent-root, .agent-dock {
  width: 100%;
  height: 100%;
  min-width: 0;
  min-height: 0;
}
.agent-dock {
  container: chat / inline-size;
  background: var(--app-card);
}
.panel {
  --panel-gutter: clamp(12px, 4cqi, 28px);
  --message-font: 14px;
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  min-width: 0;
  overflow: auto;
}
.panel-head {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  flex-shrink: 0;
  padding: 14px var(--panel-gutter);
  border-bottom: 1px solid var(--app-border-weak);
}
.head-left {
  display: flex;
  align-items: center;
  gap: 12px;
  flex: 1 1 auto;
  min-width: 0;
}
.head-left > div { min-width: 0; }
.head-avatar, .avatar {
  width: 38px;
  height: 38px;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  border-radius: 11px;
  background: var(--app-brand-soft);
  color: var(--app-brand-deep);
}
.head-avatar svg { width: 22px; height: 22px; }
.head-title, .model-status span:last-child, .sess-title, .active-note strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.head-title {
  font-size: 15px;
  font-weight: 650;
  color: var(--app-text-1);
  line-height: 1.45;
}
.model-status {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 2px;
  font-size: var(--font-caption);
  color: var(--app-text-3);
  line-height: 1.45;
}
.dot { width: 6px; height: 6px; flex: none; border-radius: 50%; }
.dot.on { background: var(--app-brand); }
.dot.off { background: var(--el-color-warning); }

.session-bar {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  flex-shrink: 0;
  padding: 10px var(--panel-gutter);
  border-bottom: 1px solid var(--app-border-weak);
}
.sess-toggle, .icon-btn, .sess-select, .sess-del {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  flex: none;
  height: var(--control-h);
  padding: 0;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--app-text-2);
  font: inherit;
  font-size: 13px;
  cursor: pointer;
}
.sess-toggle { padding-inline: var(--space-sm); }
.icon-btn { width: var(--control-h); }
.sess-toggle svg, .icon-btn svg { width: 18px; height: 18px; }
.icon-btn:hover, .sess-toggle:hover, .sess-toggle[aria-expanded="true"] {
  background: var(--app-brand-soft);
  color: var(--app-brand-deep);
}
.sess-model { flex: 1; min-width: 0; }
.session-list {
  max-height: min(220px, 25dvh);
  min-height: 80px;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 6px 10px;
  border-bottom: 1px solid var(--app-border-weak);
}
.sess-row {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  padding: 2px 6px;
  border-radius: var(--radius-sm);
}
.sess-select {
  flex: 1;
  justify-content: space-between;
  min-width: 0;
  padding-inline: 6px;
}
.sess-row:hover { background: var(--app-bg); }
.sess-row.on { background: var(--app-brand-soft); }
.sess-row.on .sess-title { color: var(--app-brand-deep); font-weight: 600; }
.sess-meta {
  flex: none;
  font-size: var(--font-caption);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.sess-del { width: 30px; height: 30px; color: var(--app-text-3); }
.sess-del svg { width: 16px; height: 16px; }
.sess-del:hover { background: var(--el-color-danger-light-9); color: var(--el-color-danger); }
.sess-empty { padding: var(--space-sm); font-size: 13px; color: var(--app-text-2); }
.cfg-tip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--space-xs);
  margin: 12px var(--panel-gutter) 0;
  padding: 8px 12px;
  border-radius: var(--radius-sm);
  background: var(--app-bg);
  color: var(--app-text-2);
  font-size: 13px;
  line-height: 1.7;
}

.msg-list {
  flex: 1 0 110px;
  min-width: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: var(--panel-gutter);
  display: flex;
  flex-direction: column;
  gap: 22px;
}
.msg-list:focus-visible { outline-offset: -2px; }
.welcome {
  margin: auto;
  width: min(100%, 620px);
  flex: none;
  color: var(--app-text-2);
  font-size: 13px;
}
.welcome-t {
  font-size: clamp(19px, 4cqi, 24px);
  font-weight: 650;
  color: var(--app-text-1);
  line-height: 1.4;
  margin: 0;
}
.welcome-s { line-height: 1.7; margin: 6px 0 18px; }
.chips {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 240px), 1fr));
  gap: var(--space-sm);
}
.chip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  border: 1px solid var(--app-border);
  background: var(--app-card);
  color: var(--app-text-2);
  font: inherit;
  line-height: 1.6;
  padding: 11px 13px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition: background-color var(--dur-fast) ease, border-color var(--dur-fast) ease;
  text-align: left;
}
.chip svg { flex: none; width: 16px; height: 16px; color: var(--app-brand-deep); }
.chip:hover {
  border-color: color-mix(in srgb, var(--app-brand) 50%, var(--app-card));
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
}

.msg {
  display: flex;
  gap: 12px;
  flex: none;
  min-width: 0;
  width: min(100%, 840px);
  margin-inline: auto;
}
.msg.user { justify-content: flex-end; }
.avatar {
  width: 30px;
  height: 30px;
  border-radius: var(--radius-sm);
}
.avatar svg { width: 18px; height: 18px; }
.firefly-avatar {
  position: relative;
  overflow: hidden;
  border: 1px solid var(--app-border);
  background: radial-gradient(ellipse at 85% 80%, var(--firefly-aurora), transparent 76%), var(--app-brand-soft);
}
.firefly-avatar img {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: contain;
  transform: scale(1.9);
  transform-origin: 50% 12%;
}
.bubble {
  font-size: var(--message-font);
  line-height: 1.75;
  color: var(--app-text-1);
}
.bubble.user {
  max-width: 85%;
  padding: 10px 14px;
  border-radius: 12px 12px 4px 12px;
  background: var(--app-brand-soft);
  overflow-wrap: anywhere;
}
.bubble.user > span { white-space: pre-wrap; }
html.dark[data-skin="firefly"] .bubble.user { background: var(--app-brand); }
/* 用户提问保留气泡（一眼能分清谁说的）；AI 回答不套框，直接铺满面板，
   像一篇文档那样读——短栏里再套一层 82% 的气泡，等于把正文挤成 330px。 */
.bubble.assistant {
  background: transparent;
  border: 0;
  border-radius: 0;
  padding: 0;
  max-width: 100%;
  flex: 1 1 auto;
  min-width: 0;
  /* 不用 break-word：它会把 AutoConfiguration.imports 这类标识符从中间劈开 */
  word-break: normal;
  overflow-wrap: anywhere;
}
.bubble.assistant .md-body {
  min-width: 0;
  overflow-x: auto;
}

/* ---- AI 回答的排版：按"对话内阅读"收档 ----
   全局那套是给笔记页的宽栏调的（正文 15px/1.8、标题 26/21/18px —— 见 style.css 的 `--md-h*`），
   拿到 ~450px 的面板里就又大又散：标题像横幅、段间距过大、表格被挤到逐字换行。
   窄栏正文 14px，宽栏正文 15px。标题使用 1.3/1.18/1.06/1em。
   注意：全局标题字号带 !important，所以下面这几条字号**也必须带 !important** 才能生效
   —— 光靠"选择器更具体"胜不过 !important。 */
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview) {
  font-size: var(--message-font);
  line-height: 1.72;
  padding: 0;
  background: transparent;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview p) {
  margin: 0.55em 0;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h1),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h2),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h3),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h4),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h5),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h6) {
  /* 预览主题给标题设了 word-break:break-all，会把英文标识符拦腰截断 */
  word-break: normal;
  overflow-wrap: anywhere;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h1) {
  /* !important 是必须的：全站标题字号（style.css）带 !important，而悬浮面板是窄栏，
     刻意用更小的一套比例（1.3/1.18/1.06/1em）。这里靠"更具体的选择器 + !important"胜过它，
     否则窄栏里的标题会跳到 26/21/18px，一条回答的标题比面板还宽。 */
  font-size: 1.3em !important;
  margin: 1.05em 0 0.4em;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h2) {
  font-size: 1.18em !important;
  margin: 1.05em 0 0.4em;
  padding-bottom: 0;
  border-bottom: 0; /* 窄栏里这条 GitHub 点线太抢眼，去掉 */
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h3) {
  font-size: 1.06em !important;
  margin: 0.95em 0 0.35em;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h4),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h5),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview h6) {
  font-size: 1em !important;
  margin: 0.85em 0 0.3em;
}
/* 首尾不留白：回答的开头贴着事件角标，结尾贴着操作按钮 */
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview > :first-child) {
  margin-top: 0;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview > :last-child) {
  margin-bottom: 0;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview ul),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview ol) {
  margin: 0.5em 0;
  padding-left: 1.35em;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview li) {
  margin: 0.18em 0;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview blockquote) {
  margin: 0.7em 0;
  padding: 0.1em 0.85em;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview hr) {
  margin: 1.1em 0;
}
/* 表格：width:auto 会被压到列宽内逐字换行；改成按内容撑开 + 超出横向滚动 */
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview table) {
  width: max-content;
  min-width: 100%;
  margin: 0.7em 0;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview th) {
  white-space: nowrap;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview th),
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview td) {
  padding: 0.4em 0.75em;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview td) {
  min-width: 4.5em;
}
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview pre) {
  margin: 0.6em 0;
}
/* 窄栏行内代码保持可读。 */
.bubble.assistant .md-body :deep(.md-editor-preview.md-editor-preview code) {
  font-size: 0.92em;
}


/* 多行思考记录默认折叠，避免挤占答复。 */
.think {
  margin: 0 0 10px;
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius);
  background: var(--app-bg);
}
.think-head {
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  font-size: 12px;
  color: var(--app-text-2);
  user-select: none;
}
.think-head:hover {
  color: var(--app-brand-deep);
}
.think-head svg { width: 14px; height: 14px; margin-left: auto; }
.think[open] .think-head svg { transform: rotate(180deg); }
.think-body:focus-visible { outline-offset: -2px; }
.think-title {
  font-weight: 600;
}
.think-meta {
  color: var(--app-text-3);
}
/* 长思考要能滚动：几千字全摊开会把整条对话推得找不着回答 */
.think-body {
  max-height: 320px;
  overflow: auto;
  padding: 0 12px 10px;
  font-size: 12.5px;
  line-height: 1.8;
  color: var(--app-text-2);
  white-space: pre-wrap;
  word-break: break-word;
}

/* 回答来源 */
.ref-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
  font-size: var(--font-caption);
  color: var(--app-text-2);
}

.ref-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  overflow: hidden;
  white-space: nowrap;
  padding: 2px 7px;
  border: 1px solid var(--app-border);
  border-radius: 999px;
  font: inherit;
  color: inherit;
  background: transparent;
}
.ref-item-link { cursor: pointer; }
.ref-item-link:hover { border-color: var(--app-brand); color: var(--app-brand-deep); }
.ref-item-link:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 2px; }
.ref-label { flex-shrink: 0; font-weight: 600; }
.ref-guide .ref-item { border-style: dashed; }
.ref-guide-note { color: var(--app-text-2); }
.ref-title {
  max-width: 200px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ref-channels {
  max-width: 64%;
  overflow: hidden;
  text-overflow: ellipsis;
  color: var(--app-brand-deep);
}

.grounding-line { margin: 8px 0; padding: 6px 9px; border-left: 2px solid var(--app-border); color: var(--app-text-2); font-size: 12px; line-height: 1.6; }
.grounding-line.verified { border-color: var(--app-brand); }
.grounding-line.unsupported, .grounding-line.unchecked { border-color: var(--el-color-warning); }
.grounding-line summary { cursor: pointer; }
.grounding-line p { margin: 5px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.grounding-line ul { margin: 5px 0 0; padding-left: 20px; }
.grounding-line li { overflow-wrap: anywhere; }

/* 错误与恢复操作保留在原消息位置。 */
.err {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-left: 2px solid var(--el-color-danger);
  background: var(--el-color-danger-light-9);
  border-radius: 6px;
  color: var(--el-color-danger);
  font-size: 13px;
}
.latest-row { display: flex; justify-content: center; height: 0; z-index: 1; }
.latest-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  transform: translateY(-38px);
  height: 30px;
  padding: 0 12px;
  border: 1px solid var(--app-border);
  border-radius: 18px;
  box-shadow: 0 2px 10px color-mix(in srgb, var(--app-text-1) 8%, transparent);
  background: var(--app-card);
  color: var(--app-text-2);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}
.latest-btn:hover { color: var(--app-brand-deep); border-color: var(--app-brand); }
.latest-btn svg { width: 14px; height: 14px; }
.panel button:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: 2px;
}

.msg-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: stretch;
  gap: 8px;
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px solid var(--app-border-weak);
}
.act-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  min-height: 32px;
  max-width: 100%;
  white-space: normal;
  overflow-wrap: anywhere;
  line-height: 1.6;
  text-align: left;
  border: 1px solid var(--app-border);
  background: var(--app-card);
  color: var(--app-text-2);
  font-size: 12px;
  font-family: inherit;
  padding: 4px 12px;
  border-radius: 8px;
  cursor: pointer;
  transition: border-color var(--dur-fast) ease;
}
.act-btn svg { width: 14px; height: 14px; }
.act-btn:hover:not(:disabled) {
  border-color: var(--app-brand);
}
.act-btn:disabled { opacity: .6; cursor: not-allowed; }
.reply-action-status, .reply-action-error { margin: 7px 0 0; font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.reply-action-status { color: var(--app-text-2); }
.reply-action-error { color: var(--el-color-danger); }
.act-btn.primary {
  background: var(--app-brand);
  border-color: var(--app-brand);
  color: var(--app-card);
  font-weight: 500;
}
.msg-actions .act-btn.primary {
  background: var(--app-brand-deep);
  border-color: var(--app-brand-deep);
  color: var(--app-card);
}
.saved-tag {
  margin-top: 8px;
  font-size: 12px;
  color: var(--app-brand-deep);
}

/* 与消息正文和输入区对齐，长预览在确认框内滚动。 */
.pending-box {
  container-type: inline-size;
  width: min(840px, calc(100% - 2 * var(--panel-gutter)));
  margin: 0 auto var(--space-sm);
  padding: 10px 12px;
  border: 1px solid color-mix(in srgb, var(--app-brand) 35%, var(--app-border));
  border-radius: 10px;
  background: color-mix(in srgb, var(--app-brand) 6%, transparent);
  max-height: min(360px, 42vh);
  overflow-y: auto;
  flex-shrink: 0;
}

.pending-head {
  margin-bottom: 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--app-brand-deep);
}

.pending-item {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 0;
}

.pending-body { flex: 1 1 220px; min-width: 0; }
.pending-state { margin: 6px 0 0; color: var(--app-text-2); font-size: var(--font-caption); line-height: 1.6; }
.edit-preview { margin-top: 6px; font-size: 12px; color: var(--app-text-2); }
.edit-preview summary { cursor: pointer; color: var(--app-brand-deep); }
.command-preview {
  max-height: 14rem;
  overflow: auto;
  margin: var(--space-sm) 0 0;
  padding: var(--space-sm);
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius);
  background: var(--app-code-bg);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.edit-preview-list { margin-top: 6px; }
.edit-preview-change + .edit-preview-change { margin-top: 10px; }
.edit-preview-label { font-weight: 600; color: var(--app-text-1); }
.edit-preview-caption { margin: 4px 0 2px; font-size: 11px; }
.edit-preview pre { padding: 6px 8px; margin: 0; border-radius: 5px; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 11px; line-height: 1.5; }
.edit-preview-rendered { border-radius: 5px; background-color: transparent; }
.edit-preview-rendered :deep(.md-editor-preview-wrapper) { padding: 6px 8px; }
.edit-preview-rendered :deep(.md-editor-preview) { font-size: 12px; line-height: 1.5; }
.edit-preview-rendered :deep(p) { margin: 0; }
.edit-preview-before { background: color-mix(in srgb, #e34e58 10%, var(--app-bg)); }
.edit-preview-after { background: color-mix(in srgb, #239b68 10%, var(--app-bg)); }
.batch-change-list, .batch-receipt-list { list-style: none; padding: 0; margin: 8px 0 0; }
.batch-change + .batch-change { border-top: 1px solid var(--app-border-weak); margin-top: 10px; padding-top: 10px; }
.batch-target { font-weight: 600; color: var(--app-text-1); overflow-wrap: anywhere; }
.batch-location { margin: 2px 0; font-size: var(--font-caption); overflow-wrap: anywhere; }
.batch-difference { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 12rem), 1fr)); gap: 6px; }
.batch-receipt {
  margin-top: 10px;
  padding: 8px 10px;
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius);
  background: var(--app-bg);
  color: var(--app-text-2);
  font-size: var(--font-caption);
  overflow-wrap: anywhere;
}
.batch-receipt summary { cursor: pointer; font-weight: 600; color: var(--app-brand-deep); }
.batch-receipt p { margin: 4px 0 0; }
.batch-receipt-list li { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 4px 8px; }
.batch-receipt-list li + li { padding-top: 5px; margin-top: 5px; border-top: 1px solid var(--app-border-weak); }
.batch-receipt-list p { flex-basis: 100%; margin: 0; }
.batch-receipt-status { padding: 1px 5px; border-radius: 4px; background: var(--app-code-bg); color: var(--app-text-1); }
.batch-receipt-applied { background: var(--app-brand-soft); }
.batch-receipt-failed { background: var(--el-color-danger-light-9); }
.source-patch-meta {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 3px 9px;
  margin: 7px 0;
  overflow-wrap: anywhere;
}
.source-patch-meta dd { margin: 0; color: var(--app-text-1); }
.source-patch-files {
  margin: 6px 0;
  padding-inline-start: 18px;
  overflow-wrap: anywhere;
}
.source-patch-preview pre.source-patch-diff {
  max-height: min(12rem, 28vh);
  padding: 8px;
  border: 1px solid var(--app-border-weak);
  background: var(--app-code-bg);
  color: var(--app-text-1);
  overflow: auto;
  overscroll-behavior-x: contain;
  white-space: pre;
  overflow-wrap: normal;
}
.source-patch-receipt {
  margin-top: 10px;
  padding: 8px 10px;
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius);
  background: var(--app-bg);
  color: var(--app-text-2);
  font-size: var(--font-caption);
  overflow-wrap: anywhere;
}
.source-patch-receipt summary { cursor: pointer; font-weight: 600; color: var(--app-brand-deep); }
.source-patch-receipt p { margin: 4px 0 0; }
.batch-receipt summary:focus-visible, .batch-preview summary:focus-visible, .pending-box:focus-visible,
.source-patch-receipt summary:focus-visible, .source-patch-preview summary:focus-visible, .source-patch-diff:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: 2px;
}
.pending-btns button:disabled { opacity: .6; cursor: wait; }

.pending-item + .pending-item {
  border-top: 1px dashed var(--app-border);
}

.pending-sum {
  min-width: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--app-text-1);
  overflow-wrap: anywhere;
}

.pending-btns {
  display: inline-flex;
  flex-wrap: wrap;
  max-width: 100%;
  margin-left: auto;
  gap: 6px;
  flex: none;
}
@container (max-width: 400px) {
  .pending-content-batch .pending-btns, .pending-source-patch .pending-btns {
    position: sticky;
    bottom: 0;
    flex-basis: 100%;
    justify-content: flex-end;
    padding: 5px 6px;
    border: 1px solid var(--app-border-weak);
    border-radius: 6px;
    background: var(--app-card);
  }
}

.panel-foot {
  flex: none;
  width: 100%;
  max-width: calc(840px + 2 * var(--panel-gutter));
  margin-inline: auto;
  padding: 6px var(--panel-gutter) var(--panel-gutter);
}
.draft-attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 2px;
  margin: 0 0 6px;
  list-style: none;
  max-height: 18dvh;
  overflow-y: auto;
}
.sent-attachments { padding: 0; margin: 4px 0 0; list-style: none; font-size: 12px; overflow-wrap: anywhere; }
.attachment-hint, .attachment-error { margin: 0 0 6px; font-size: 12px; color: var(--app-text-2); overflow-wrap: anywhere; }
.attachment-error { color: var(--el-color-danger); }
.active-note {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0 0 var(--space-sm) 2px;
  color: var(--app-text-2);
  font-size: var(--font-caption);
  white-space: nowrap;
}
.active-note svg { width: 15px; height: 15px; flex: none; }
.active-note strong { min-width: 0; font-weight: 600; color: var(--app-brand-deep); }
.input-row {
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
  padding: 12px;
  border: 1px solid var(--el-border-color);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
  background: var(--app-card);
  transition: border-color var(--dur-fast) ease, box-shadow var(--dur-fast) ease;
}
.input-row:focus-within {
  border-color: var(--app-brand);
  box-shadow: 0 0 0 3px var(--app-brand-glow);
}
.chat-input {
  display: block;
  min-width: 0;
  width: 100%;
  min-height: 32px;
  max-height: min(180px, 30dvh);
  resize: vertical;
  line-height: 1.6;
  border: 0;
  background: transparent;
  color: var(--app-text-1);
  padding: 0 2px;
  font-size: var(--font-body);
  font-family: inherit;
  outline: none;
}
.chat-input::placeholder { color: var(--app-text-3); }
.composer-actions {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
}
.web-toggle {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: var(--space-xs);
  height: var(--control-h-inline);
  padding: 0 9px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius-sm);
  background: var(--app-card);
  color: var(--app-text-2);
  font: inherit;
  font-size: var(--font-caption);
  cursor: pointer;
  white-space: nowrap;
}
.web-toggle.on {
  color: var(--app-brand-deep);
  border-color: var(--app-brand-soft);
  background: var(--app-brand-soft);
}
.web-toggle:hover { border-color: var(--app-brand); }
.web-state { font-weight: 600; }
.foot-hint {
  margin: 0 0 0 auto;
  font-size: var(--font-caption);
  line-height: 1.5;
  color: var(--app-text-3);
  text-align: right;
}
.send-btn {
  flex: none;
  width: var(--control-h);
  height: var(--control-h);
  border: none;
  border-radius: 50%;
  background: var(--app-brand);
  color: var(--app-card);
  cursor: pointer;
  display: grid;
  place-items: center;
}
.send-btn:hover:not(:disabled) { background: var(--app-brand-deep); }
.send-btn:disabled { opacity: .45; cursor: not-allowed; }

@container chat (min-width: 640px) {
  .panel { --message-font: 15px; }
  .msg-list { gap: var(--space-lg); }
}
@container chat (max-width: 400px) {
  .head-left, .msg { gap: var(--space-sm); }
  .head-avatar { width: 32px; height: 32px; }
  .panel-head, .session-bar { padding-block: var(--space-sm); }
  .input-row { padding: 9px; }
  .foot-hint { font-size: 11px; }
  .sess-toggle { padding-inline: 4px; }
}
@container chat (max-width: 340px) {
  .msg.assistant > .avatar, .sess-meta > span { display: none; }
  .foot-hint { line-height: 1.4; }
}
@media (max-height: 600px) {
  .panel-head, .session-bar { padding-block: 6px; }
  .msg-list { padding-block: var(--space-sm); }
  .panel-foot { padding-bottom: var(--space-sm); }
  .input-row { gap: var(--space-xs); padding-block: var(--space-sm); }
  .chat-input { height: 34px; }
}

.save-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.save-preview {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 8px 12px;
  max-height: 260px;
  overflow: auto;
  background: var(--app-bg);
  font-size: 13px;
}

</style>
