<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, ChatDotRound, ChatLineSquare, Delete, Plus, Search } from '@element-plus/icons-vue'
import { agentWorkspaceActive, agentWorkspaceDraft, agentWorkspaceHost, agentWorkspaceSessionId } from '../composables/useAgentWorkspace.js'
import StateView from '../components/StateView.vue'
import { modelApi } from '../api'
import { MODEL_CONFIGURATION_CHANGED_EVENT, chatProfiles, chatProfileSelection } from '../utils/modelProfileView'

/**
 * 智能体（左侧主导航的第 6 个版块）：**独立会话侧栏 + 对话区**。
 *
 * 为什么会话要单独一栏，而不是塞在对话面板顶部：
 * 会话是这一页的主对象（"我聊过哪几次、哪次到哪了、这次想固定用哪个模型"），
 * 塞在面板里只能折叠着看，列表一长就没法用。分栏之后左边管"选哪次"、
 * 右边管"这次聊什么"，和参考的 CH-agent 那种结构一致。
 *
 * 与 {@link AgentPanel} 的分工：面板只负责**对话**（工具调用、待确认写操作、
 * 保存为笔记、流式事件那一千多行）；会话的增删改查与高亮由这一页负责。
 * 两边通过 window 事件通信（`lh-agent-switch` 过去、`lh-agent-current` 回来），
 * 这样面板既能被抽屉复用、也能被本页复用，不必为了共享状态再造一层 store。
 */
const sessions = ref([])
const profiles = ref([])
const activeId = agentWorkspaceSessionId
const chatHost = ref(null)
const loading = ref(false)
/** 会话列表读取失败原因。失败要看得见，别退化成"还没有会话" */
const loadError = ref('')
/** 当前会话用的模型档案 id（空 = 用默认：当前生效档案） */
const activeProfile = ref('')
const creating = ref(false)
const search = ref('')
const historyExpanded = ref(false)
const historyButton = ref(null)
const matchingSessions = computed(() => {
  const query = search.value.trim().toLowerCase()
  return query ? sessions.value.filter(s => (s.title || '新对话').toLowerCase().includes(query)) : sessions.value
})
const showHistory = computed(() => agentWorkspaceActive.value || sessions.value.length > 0 || !!loadError.value)
let listRequest = 0
let selectionRevision = 0
let selectionEstablished = false
let disposed = false

const providerOf = (id) => profiles.value.find((p) => p.id === id)

const emptyText = computed(() => {
  if (loading.value) return '正在读取会话…'
  if (sessions.value.length) return '继续之前的对话'
  return loadError.value ? '未能读取会话' : '开始第一次对话'
})

function chooseSession(id) {
  select(id)
  if (historyExpanded.value) {
    historyExpanded.value = false
    historyButton.value?.focus({ preventScroll: true })
  }
}

async function loadAll() {
  const request = ++listRequest
  const revision = selectionRevision
  loading.value = true
  loadError.value = ''
  try {
    const [s, m] = await Promise.all([modelApi.sessions(100), modelApi.profiles()])
    if (disposed || request !== listRequest) return
    sessions.value = s || []
    profiles.value = chatProfiles(m?.profiles)
    // Only initial loading chooses a default. A delayed refresh cannot undo a user selection or clear.
    if (revision !== selectionRevision) return
    if (!selectionEstablished && !agentWorkspaceDraft.value) {
      const saved = localStorage.getItem('lh-agent-session')
      select(sessions.value.some(x => x.id === saved) ? saved : sessions.value[0]?.id || '')
    }
    const cur = sessions.value.find((x) => x.id === activeId.value)
    activeProfile.value = chatProfileSelection(profiles.value, cur?.modelProfileId)
  } catch (e) {
    // 保留当前会话与列表：刷新失败不该让用户以为会话没了（原来这里直接清空，等于把故障说成"没有会话"）。
    // 但只有拦截器的一条 toast 不够 —— 用户滑走就没痕迹，所以再落一个可重试的持久状态位。
    if (disposed || request !== listRequest) return
    loadError.value = e?.message || '请求失败'
    historyExpanded.value = true
  } finally {
    if (!disposed && request === listRequest) loading.value = false
  }
}

/** 选中一个会话：通知面板切过去 */
function select(id) {
  const revision = ++selectionRevision
  selectionEstablished = true
  activeId.value = id
  const cur = sessions.value.find((x) => x.id === id)
  activeProfile.value = chatProfileSelection(profiles.value, cur?.modelProfileId)
  if (id) localStorage.setItem('lh-agent-session', id)
  else localStorage.removeItem('lh-agent-session')
  // 同一轮连续选择时，只把最后一次选择发给共享面板。
  nextTick(() => {
    if (!disposed && revision === selectionRevision) window.dispatchEvent(new CustomEvent('lh-agent-switch', { detail: { id } }))
  })
}

/** 新建会话：建完立刻选中（空会话也要能进去问第一句） */
async function createSession() {
  if (creating.value) return
  const revision = selectionRevision
  creating.value = true
  try {
    const s = await modelApi.newSession({ title: '新对话', modelProfileId: chatProfileSelection(profiles.value, activeProfile.value) || undefined })
    if (disposed) return
    sessions.value = [s, ...sessions.value.filter(item => item.id !== s.id)]
    if (revision === selectionRevision) {
      search.value = ''
      chooseSession(s.id)
    }
    await loadAll()
    ElMessage.success('已新建会话')
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    creating.value = false
  }
}

async function removeSession(s, e) {
  e?.stopPropagation()
  try {
    await ElMessageBox.confirm(
      `删除会话「${s.title || '新对话'}」及其全部消息？\n笔记和资料不受影响。`,
      '删除会话',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await modelApi.removeSession(s.id)
    if (disposed) return
    ElMessage.success('已删除')
    sessions.value = sessions.value.filter(item => item.id !== s.id)
    if (s.id === activeId.value) {
      select('')
    }
    await loadAll()
  } catch (err) {
    /* 拦截器已提示 */
  }
}

/** 会话换模型：写库 + 通知面板 */
async function setModel(profileId) {
  if (profileId && !chatProfileSelection(profiles.value, profileId)) return
  if (!activeId.value) {
    return
  }
  const id = activeId.value
  try {
    await modelApi.setSessionModel(id, profileId || '')
    if (disposed) return
    if (activeId.value === id) activeProfile.value = profileId || ''
    const cur = sessions.value.find((x) => x.id === id)
    if (cur) {
      cur.modelProfileId = profileId || null
    }
    window.dispatchEvent(new CustomEvent('lh-agent-session-model', { detail: { id, profileId: profileId || '' } }))
    ElMessage.success(profileId ? '本会话已固定使用该模型' : '本会话已改为默认（当前生效档案）')
  } catch (e) {
    /* 拦截器已提示 */
  }
}

/** 面板回报"当前是哪条会话"，用于同步高亮（例如你在抽屉里换了会话） */
function onCurrent(e) {
  const id = e?.detail?.id
  if (typeof id !== 'string') return
  if (id !== activeId.value) {
    selectionRevision++
    selectionEstablished = true
    activeId.value = id
  }
  if (id) localStorage.setItem('lh-agent-session', id)
  else localStorage.removeItem('lh-agent-session')
  activeProfile.value = chatProfileSelection(profiles.value, e.detail.modelProfileId)
}

onMounted(() => {
  agentWorkspaceHost.value = chatHost.value
  loadAll()
  window.addEventListener('lh-agent-current', onCurrent)
  window.addEventListener(MODEL_CONFIGURATION_CHANGED_EVENT, loadAll)
  // 面板第一次提问会自动建会话：建完要出现在侧栏里
  window.addEventListener('lh-agent-sessions-changed', loadAll)
})

onBeforeUnmount(() => {
  disposed = true
  agentWorkspaceHost.value = null
  activeId.value = ''
  listRequest++
  selectionRevision++
  window.removeEventListener('lh-agent-current', onCurrent)
  window.removeEventListener(MODEL_CONFIGURATION_CHANGED_EVENT, loadAll)
  window.removeEventListener('lh-agent-sessions-changed', loadAll)
})
</script>

<template>
  <div class="page agent-page">
    <div class="head">
      <div>
        <h2 class="page-h2">智能体</h2>
        <p class="head-sub">讨论代码、查阅资料，或把对话整理成笔记。</p>
      </div>
      <el-button v-if="agentWorkspaceActive" type="primary" :icon="Plus" :loading="creating" @click="createSession">新建会话</el-button>
    </div>

    <div class="agent-layout" :class="{ 'no-history': !showHistory }">
      <!-- 会话侧栏 -->
      <aside v-if="showHistory" class="sess-side" :class="{ expanded: historyExpanded }" aria-label="历史会话">
        <div class="side-head">
          <h3 class="side-title">最近会话 <span class="side-count">{{ sessions.length }}</span></h3>
          <button ref="historyButton" type="button" class="history-toggle" :aria-expanded="historyExpanded"
            aria-controls="session-list" @click="historyExpanded = !historyExpanded">
            <ChatLineSquare aria-hidden="true" /> 会话 <ArrowDown aria-hidden="true" />
          </button>
        </div>

        <div id="session-list" class="session-list">
          <el-input v-if="sessions.length" v-model="search" class="session-search" :prefix-icon="Search"
            clearable aria-label="搜索最近的会话标题" placeholder="搜索会话标题" />
          <div class="side-list" v-loading="loading">
            <!-- 失败态：给原因和重试。下面保留已加载的行，不清空 -->
            <StateView
              v-if="loadError && !loading"
              state="error"
              size="inline"
              title="会话列表读取失败"
              :detail="loadError"
              action-label="重试"
              @action="loadAll"
            />
            <div
              v-for="s in matchingSessions"
              :key="s.id"
              class="side-row"
              :class="{ on: s.id === activeId }"
            >
              <button type="button" class="row-main" :aria-current="s.id === activeId ? 'true' : undefined" @click="chooseSession(s.id)">
                <span class="row-title" :title="s.title">{{ s.title || '新对话' }}</span>
                <span class="row-meta">
                  <span class="row-tag" :title="providerOf(s.modelProfileId)?.name || '默认（当前生效档案）'">{{ providerOf(s.modelProfileId)?.name || '默认模型' }}</span>
                  <span>{{ s.events ?? 0 }} 条</span>
                  <time v-if="s.updatedAt" :datetime="s.updatedAt">{{ s.updatedAt.slice(5, 16).replace('T', ' ') }}</time>
                </span>
              </button>
              <button type="button" class="row-del" :aria-label="`删除会话 ${s.title || '新对话'}`" title="删除这个会话及其全部消息" @click="removeSession(s, $event)"><Delete aria-hidden="true" /></button>
            </div>
            <p v-if="!matchingSessions.length && !loading && !loadError" class="side-empty" role="status">
              {{ sessions.length ? '没有匹配的会话' : '还没有会话' }}
              <el-button v-if="sessions.length" type="primary" link @click="search = ''">清空搜索</el-button>
            </p>
          </div>
        </div>

        <div v-if="activeId" class="side-foot">
          <span class="model-label">当前会话模型</span>
          <el-select
            :model-value="activeProfile"
            class="session-profile"
            placeholder="默认（当前生效档案）"
            aria-label="选择当前会话模型"
            @change="setModel"
          >
            <el-option label="默认（当前生效档案）" value="" />
            <el-option
              v-for="p in profiles"
              :key="p.id"
              :label="p.name + '（' + p.model + '）'"
              :value="p.id"
            />
          </el-select>
        </div>
      </aside>

      <!-- 对话区 -->
      <section class="chat-area" aria-label="智能体对话">
        <div v-show="agentWorkspaceActive" ref="chatHost" class="chat-host"></div>
        <div v-if="!agentWorkspaceActive" class="chat-empty">
          <span class="empty-mark"><ChatDotRound aria-hidden="true" /></span>
          <h3 class="empty-t" role="status">{{ emptyText }}</h3>
          <p v-if="!loading && !loadError" class="empty-detail">{{ sessions.length ? '从最近会话中选择一条记录，或新建会话。' : '会话自动保存，随时可以回来继续提问。' }}</p>
          <el-button v-if="!loading" type="primary" :icon="Plus" :loading="creating" @click="createSession">新建会话</el-button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
/* 会话与消息分别滚动。窄屏时历史记录可折叠。 */
.page.agent-page {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 480px;
  container: workspace / inline-size;
}
.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-md);
  flex: none;
  min-width: 0;
}
.head > .el-button { flex: none; }
.agent-layout {
  flex: 1 1 auto;
  display: grid;
  grid-template-columns: clamp(268px, 24%, 316px) minmax(0, 1fr);
  gap: var(--space-md);
  min-height: 0;
  min-width: 0;
}
.agent-layout.no-history { grid-template: minmax(0, 1fr) / minmax(0, 1fr); }
.sess-side, .chat-area {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-sm);
  background: var(--app-card);
  overflow: hidden;
}
.side-head { padding: var(--space-md) var(--space-md) 12px; }
.side-title {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: var(--app-text-1);
}
.side-count {
  padding: 2px 7px;
  border-radius: var(--radius-sm);
  color: var(--app-text-2);
  font-size: var(--font-caption);
  font-weight: 500;
  font-variant-numeric: tabular-nums;
  background: var(--app-bg);
}
.history-toggle { display: none; }
.session-list {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}
.session-search {
  width: auto;
  margin: 0 12px 10px;
  flex: none;
}
.session-search :deep(.el-input__wrapper) { background-color: var(--app-bg); }
.side-list {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 2px var(--space-sm) var(--space-sm);
}
.side-row {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 0 6px 0 10px;
  border-radius: var(--radius-sm);
  transition: background-color var(--dur-fast) ease;
}
.side-row + .side-row { margin-top: var(--space-xs); }
.side-row:hover { background: var(--app-bg); }
.side-row.on { background: var(--app-brand-soft); }
.row-main {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 10px 0;
  border: 0;
  border-radius: 4px;
  background: transparent;
  text-align: left;
  font: inherit;
  cursor: pointer;
}
.row-main:focus-visible, .row-del:focus-visible, .history-toggle:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: 1px;
}
.row-title {
  font-size: var(--font-body);
  line-height: 1.45;
  font-weight: 500;
  color: var(--app-text-1);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.side-row.on .row-title { color: var(--app-brand-deep); font-weight: 650; }
.row-meta {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  font-size: var(--font-caption);
  line-height: 1.5;
  color: var(--app-text-2);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.row-meta time { margin-left: auto; }
.row-tag { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.row-del {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  flex: none;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--app-text-3);
  cursor: pointer;
}
.row-del svg, .history-toggle svg { width: 16px; height: 16px; }
@media (hover: hover) and (pointer: fine) {
  .row-del { opacity: 0; }
  .side-row:hover .row-del,
  .side-row.on .row-del,
  .side-row:focus-within .row-del { opacity: 1; }
}
.row-del:hover {
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger);
}
.side-empty {
  display: grid;
  justify-items: center;
  gap: var(--space-sm);
  padding-block: var(--space-md);
  color: var(--app-text-2);
  font-size: 13px;
}
.side-foot { padding: 12px var(--space-md) var(--space-md); border-top: 1px solid var(--app-border-weak); flex: none; min-width: 0; }
.model-label { display: block; margin-bottom: var(--space-sm); color: var(--app-text-2); font-size: 13px; font-weight: 500; }
.session-profile { width: 100%; }

.chat-empty {
  display: grid;
  flex: 1;
  justify-items: center;
  align-content: center;
  gap: var(--space-sm);
  text-align: center;
  padding: var(--space-md);
}
.empty-mark {
  display: grid;
  place-items: center;
  width: 56px;
  height: 56px;
  margin-bottom: var(--space-sm);
  border-radius: var(--radius-xl);
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
}
.empty-mark svg { width: 30px; height: 30px; }
.chat-host { flex: 1; min-width: 0; min-height: 0; }
.empty-t { margin: 0; font-size: 19px; color: var(--app-text-1); }
.empty-detail { margin: 0 0 12px; font-size: 13px; line-height: 1.7; color: var(--app-text-2); }

/* 嵌入面板铺满对话区：面板默认承载方式是"固定右侧 480px 抽屉"，这一页不要那个形状。
   用 :deep 从父级钉死，避免依赖两处 CSS 的优先级先后 */
.chat-area :deep(.agent-root),
.chat-area :deep(.agent-dock),
.chat-area :deep(.agent-dock.embedded) {
  position: static;
  right: auto;
  bottom: auto;
  width: 100%;
  height: 100%;
  transform: none;
  border-left: 0;
  box-shadow: none;
  pointer-events: auto;
  z-index: auto;
}
.chat-area :deep(.panel) {
  width: 100%;
  height: 100%;
}

@container workspace (max-width: 780px) {
  .agent-layout { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto minmax(264px, 1fr); gap: var(--space-sm); }
  .sess-side {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
    align-items: center;
    gap: 0 var(--space-sm);
    padding: var(--space-sm);
  }
  .side-head { padding: 0; }
  .history-toggle {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 0 var(--space-sm);
    min-height: var(--control-h);
    font: inherit;
    font-size: 13px;
    cursor: pointer;
    color: var(--app-brand-deep);
    background: var(--app-brand-soft);
    border: 0;
    border-radius: var(--radius-sm);
  }
  .history-toggle[aria-expanded="true"] svg:last-child { transform: rotate(180deg); }
  .side-title, .model-label, .sess-side:not(.expanded) .session-list { display: none; }
  .side-foot { grid-column: 2; grid-row: 1; padding: 0; border: 0; }
  .session-list { grid-column: 1 / -1; grid-row: 2; margin-top: var(--space-sm); }
  .session-search { margin: 0 0 6px; }
  .side-list { max-height: min(210px, 25dvh); padding: 2px; }
  .row-del { opacity: 1; width: 32px; height: 32px; }
}
@container workspace (max-width: 520px) {
  .head-sub { display: none; }
  .head { margin-bottom: 12px; }
}
@media (max-height: 600px) {
  .head-sub { display: none; }
  .head { margin-bottom: 10px; }
}
</style>
