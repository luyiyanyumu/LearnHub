<script setup>
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ChatLineSquare, Collection, Connection, CopyDocument, FolderOpened, Histogram, MagicStick, Monitor, Moon, Operation, Plus, PriceTag, Setting, Sunny, Upload } from '@element-plus/icons-vue'
import { categoryApi, tagApi, settingsApi, aiApi, wikiApi, modelApi } from '../api'
import { knowledgeMaintenanceApi } from '../api/knowledgeMaintenance.js'
import { sourceWorkspaceApi } from '../api/sourceWorkspace.js'
import { APPEARANCE_SKINS, isDark, setSkin, setThemeMode, skin, themeMode } from '../composables/useTheme'
import { agentLauncherVisible, setAgentLauncherVisible } from '../composables/useAgentLauncher.js'
import { noteSelectionToolbarVisible, setNoteSelectionToolbarVisible } from '../composables/useNoteSelectionToolbar.js'
import { maintenanceUpdateHint } from '../utils/knowledgeIndexView'
import { extractPromptFromMd } from '../utils/promptFromMd'
import { MODEL_CONFIGURATION_CHANGED_EVENT, MODEL_GROUPS as MODEL_PROFILE_GROUPS, canRemoveProfile, chatProfiles, createModelDiscoveryLoader,
  discoveredModelSelection, embeddingProfileSpaceChanged, isEmbeddingTask, paramProfileSelection,
  preferredDiscoveredModels, profilePurpose, profileSaveBody, profileTargetsForTask, routingPurpose, routingTargetLabel } from '../utils/modelProfileView'

const props = defineProps({ initialPane: { type: String, default: '' } })
const visible = defineModel({ type: Boolean, default: false })
const maintenanceStatus = ref(null)
const embeddingMaintenanceHint = computed(() => maintenanceUpdateHint(maintenanceStatus.value))
let maintenanceRead = 0
let settingsDisposed = false
async function refreshMaintenanceStatus() {
  const ticket = ++maintenanceRead
  try {
    const status = await knowledgeMaintenanceApi.status()
    if (!settingsDisposed && ticket === maintenanceRead) maintenanceStatus.value = status
  } catch {
    if (!settingsDisposed && ticket === maintenanceRead) maintenanceStatus.value = null
  }
}

const activeTab = ref('ai')
const saving = ref(false)
const loading = ref(false)
const testing = ref(false)
const configuredModel = ref('')
const presetLabel = ref('')

// ---------- AI / 外观设置 ----------
/** AI 相关字段（顺序即 diff / 重置顺序）。润色/格式提示词已移出：它们是技能文件，不再走设置接口 */
const AI_FIELDS = [
  'baseUrl', 'apiKey', 'model', 'maxTokens', 'temperature',
  'thinking', 'reasoningEffort', 'chatPrompt', 'webEnabled',
]
const emptyForm = () => ({
  baseUrl: '', apiKey: '', model: '', maxTokens: '', temperature: '',
  thinking: '', reasoningEffort: '', chatPrompt: '', webEnabled: '1',
})

/**
 * 设置分组。原来是一个「外观与 AI」标签页里塞了 8 个 section
 * （其中一个"旧配置"就 182 行），滚起来又长又找不到东西；
 * 现在拆成左侧分组菜单 + 右侧只显示当前分组，一屏就能看完一组。
 */
const pane = ref('appearance')
const paneScroll = ref(null)
const paneHeading = ref(null)
const profileNameInput = ref(null)
const KnowledgeSettingsPanel = defineAsyncComponent(() => import('./KnowledgeSettingsPanel.vue'))
const ModelUsagePanel = defineAsyncComponent(() => import('./ModelUsagePanel.vue'))
const knowledgeMounted = ref(false)
const knowledgePanel = ref(null)
const knowledgeState = ref({ dirty: false, saving: false, loaded: false, view: 'parameters', count: 0 })
watch(pane, value => { if (value === 'knowledge') knowledgeMounted.value = true })
const PANES = [
  { id: 'appearance', name: '外观', icon: Monitor },
  { id: 'model', name: '模型', icon: Connection },
  { id: 'model-usage', name: '模型用量', icon: Histogram },
  { id: 'knowledge', name: '知识库', icon: Collection },
  { id: 'prompt', name: '对话提示词', icon: ChatLineSquare },
  { id: 'skill', name: '技能', icon: MagicStick },
  { id: 'category', name: '分类', icon: FolderOpened },
  { id: 'tag', name: '标签', icon: PriceTag },
  { id: 'cli', name: '命令行', icon: Operation },
]
const currentPane = computed(() => PANES.find(section => section.id === pane.value))
const appCommand = computed(() => {
  const origin = globalThis.location?.origin
  return origin ? `learnhub app list --base-url ${origin}` : 'learnhub app list'
})
const sourceWorkspaceStatus = ref(null)
const sourceStatusLoading = ref(false)
const sourceStatusError = ref('')
const knownSourceShells = { powershell: 'PowerShell', cmd: 'CMD', bash: 'Bash' }
const sourceShells = computed(() => {
  const shells = sourceWorkspaceStatus.value?.shells
  if (!Array.isArray(shells)) return []
  const labels = shells.filter(shell => Object.hasOwn(knownSourceShells, shell)).map(shell => knownSourceShells[shell])
  return [...new Set(labels)]
})
const sourceStatusLabel = computed(() => {
  if (sourceStatusLoading.value) return '正在检查'
  if (sourceStatusError.value) return '读取失败'
  if (sourceWorkspaceStatus.value?.available) return '已连接'
  return sourceWorkspaceStatus.value?.configured ? '未连接' : '未配置'
})
let sourceStatusRequest = null

function resetSourceWorkspaceStatus() {
  sourceStatusRequest?.abort()
  sourceStatusRequest = null
  sourceWorkspaceStatus.value = null
  sourceStatusLoading.value = false
  sourceStatusError.value = ''
}

async function refreshSourceWorkspaceStatus() {
  resetSourceWorkspaceStatus()
  const request = new AbortController()
  sourceStatusRequest = request
  sourceStatusLoading.value = true
  try {
    const status = await sourceWorkspaceApi.status(request.signal)
    if (sourceStatusRequest !== request) return
    if (typeof status?.configured !== 'boolean' || typeof status?.available !== 'boolean') throw new Error('连接状态响应无效')
    sourceWorkspaceStatus.value = status
  } catch {
    if (sourceStatusRequest === request) sourceStatusError.value = '暂时无法读取源码连接状态，请刷新重试。'
  } finally {
    if (sourceStatusRequest === request) {
      sourceStatusRequest = null
      sourceStatusLoading.value = false
    }
  }
}

watch([visible, pane], ([open, section], _previous, onCleanup) => {
  if (open && section === 'cli') {
    void refreshSourceWorkspaceStatus()
    onCleanup(resetSourceWorkspaceStatus)
  }
})
watch(pane, () => {
  if (paneScroll.value) paneScroll.value.scrollTop = 0
}, { flush: 'post' })

async function openModelSettings() {
  pane.value = 'model'
  await nextTick()
  paneHeading.value?.focus({ preventScroll: true })
}

async function copyAppCommand() {
  try {
    await navigator.clipboard.writeText(appCommand.value)
    ElMessage.success('已复制命令')
  } catch {
    ElMessage.info('请选中命令后复制')
  }
}
/** 模型分工表：每个任务指向哪个**模型档案**（含"为什么是这个默认"） */
const routing = ref({ table: [], targets: [] })
const routingBusy = ref(false)

/** 模型档案列表（接口**不返回明文密钥**，只有 hasKey / keyHint） */
const profiles = ref([])
const presets = ref([])
const modelGroup = ref('chat')
const probingId = ref('')
const savingProfile = ref(false)
const editor = ref({ open: false, id: '', name: '', provider: 'custom', purpose: 'chat', baseUrl: '', apiKey: '', model: '', note: '', hasKey: false, keyHint: '', supportsImages: false, jsonPrefill: false })
const chatProfileOptions = computed(() => chatProfiles(profiles.value))
const groupRoutes = computed(() => routing.value.table.filter(row => routingPurpose(row) === modelGroup.value))
const assignedOcrProfiles = computed(() => new Set(routing.value.table.filter(row => routingPurpose(row) === 'ocr').map(row => row.target)))
const taskHints = {
  decorative: '使用云端模型时，原文裁图和待核对的识别文字会发送到所选服务。',
  triple: '资料会分批抽取，云端模型调用量大时费用可能较高，建议优先选择本地大语言模型。',
}
const groupProfiles = computed(() => profiles.value.filter(profile => profilePurpose(profile) === modelGroup.value))
const groupPresets = computed(() => presets.value.filter(preset => profilePurpose(preset) === modelGroup.value))
const editorProviders = computed(() => presets.value.filter(preset =>
  (profilePurpose(preset) === 'ocr') === (editor.value.purpose === 'ocr')))
const editorOcrProvider = computed(() => editor.value.purpose === 'ocr'
  ? editorProviders.value.find(preset => preset.provider === editor.value.provider) : null)
const editorOcrRoute = computed(() => editor.value.purpose === 'ocr'
  ? routing.value.table.find(row => routingPurpose(row) === 'ocr' && row.provider === editor.value.provider) : null)
const editorActiveChat = computed(() => !!profiles.value.find(p => p.id === editor.value.id && p.active && profilePurpose(p) === 'chat'))
const embeddingTarget = computed(() => routing.value.table.find(isEmbeddingTask)?.target || 'disabled')

/**
 * 「获取模型」：按编辑器里**当前填的**地址 + 密钥，让服务自己列出有哪些模型。
 *
 * <p>为什么需要：模型名原来全靠手敲，`qwen3.8-flash-next-coder-iq1_m` 敲错一个字符
 * 要到「测试」或真正调用时才 404。现在列出来让用户选；选不到的仍然可以手填（下拉允许自由输入）。
 *
 * <p>后端会顺手修三类地址错误（缺 /v1、容器里写 localhost、误贴完整接口地址），
 * 成功时若用了修正后的地址，这里直接替用户把 Base URL 改掉并说明原因。
 */
const discovery = ref({ loading: false, models: [], message: '', hint: '', ok: null })
const discoveryModels = computed(() => preferredDiscoveredModels(discovery.value.models, editor.value.purpose))
const discoveryLoader = createModelDiscoveryLoader({
  load: input => modelApi.discoverModels({ profileId: input.profileId, baseUrl: input.baseUrl, apiKey: input.apiKey }),
  onState: state => { discovery.value = state },
  onResult(result, input) {
    const e = editor.value
    if (!e.open || (e.id || null) !== input.profileId || profilePurpose(e) !== input.purpose) return
    if (result.ok && result.suggestedBaseUrl) e.baseUrl = result.suggestedBaseUrl
    if (result.ok) e.model = discoveredModelSelection(result.models, input.purpose, e.model)
  },
})

function resetDiscovery() {
  discoveryLoader.reset()
}
watch(() => editor.value.open, open => { if (!open) resetDiscovery() }, { flush: 'sync' })
onBeforeUnmount(() => { discoveryLoader.dispose(); settingsDisposed = true; maintenanceRead++ })

function notifyModelConfigurationChanged() {
  window.dispatchEvent(new CustomEvent(MODEL_CONFIGURATION_CHANGED_EVENT))
}

async function discoverModels() {
  const e = editor.value
  if (!e.baseUrl.trim()) {
    ElMessage.warning('先填 Base URL')
    return
  }
  await discoveryLoader.request({ profileId: e.id || null, baseUrl: e.baseUrl.trim(),
    // A blank key on an existing profile means the backend uses its stored key.
    apiKey: e.apiKey.trim() || null, purpose: profilePurpose(e) })
}

/** 编辑中的档案：云端地址 + 没有已存密钥 + 这次也没填 = 保存后调用必然 401 */
const editorMissingKey = computed(() => {
  const e = editor.value
  return !e.hasKey && !String(e.apiKey || '').trim() && !isLocalUrl(e.baseUrl)
})

/** 当前模型名是否在获取到的列表里（不在时给个温和提示，不阻止保存：有些服务不列全） */
const modelNotListed = computed(() => {
  const d = discovery.value
  const m = editor.value.model.trim()
  return d.ok && d.models.length > 0 && m && !d.models.some((x) => x.id === m)
})

async function loadRouting() {
  try {
    const d = await modelApi.profiles()
    profiles.value = d.profiles || []
    presets.value = d.presets || []
    // 分工表的目标就是档案列表，一起刷新，避免"档案改了、下拉还是旧的"
    routing.value = { table: d.routing || [], targets: d.profiles || [] }
    // 参数页默认落在当前激活档案上；该档案被删了就回退第一个
    paramProfile.value = paramProfileSelection(profiles.value, paramProfile.value, d.activeId)
    loadParamOf(paramProfile.value)
  } catch (e) {
    routing.value = { table: [], targets: [] }
  }
}

const PROVIDER_LABEL = {
  deepseek: 'DeepSeek', kimi: 'Kimi', ark: '火山方舟', openai: 'OpenAI',
  ollama: '本地 Ollama', lmstudio: '本地 LM Studio', vllm: '本地 vLLM', custom: '自定义',
  tesseract: 'Tesseract OCR', ppstructure: 'PP-StructureV3', deepseek_ocr: 'DeepSeek OCR 兼容',
}

function providerLabel(p) {
  return PROVIDER_LABEL[p] || p || '自定义'
}

/**
 * 是不是「本机 / 内网」地址 —— 这类服务通常不需要密钥，缺密钥不算问题。
 * host.docker.internal 也算本机：后端在容器里，访问宿主机就是走它。
 */
function isLocalUrl(url) {
  const s = String(url || '').toLowerCase()
  if (!s) return true // 还没填地址时别提前报警
  return /\/\/(localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\]|host\.docker\.internal)(:|\/|$)/.test(s)
    || /\/\/(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(s)
}

/**
 * 云端地址 + 没密钥 = **必然** 401。
 *
 * <p>为什么要提前标出来：上游对这种请求的原话是 "Authentication Fails, Your api key: null is invalid"，
 * 应用里则显示成「该档案的 API Key 无效或未配置」—— 用户看到"密钥无效"，第一反应是"我的密钥填错了"，
 * 但真正的原因是**这个档案压根没填密钥**。在设置页直接标出来，省掉这一轮排查。
 */
function missingKey(p) {
  if (profilePurpose(p) === 'ocr') return p.provider === 'deepseek_ocr' && !p.hasKey
  return !p.hasKey && !isLocalUrl(p.baseUrl)
}

/**
 * 打开档案编辑器。
 * @param p    要编辑的档案（null = 新增）
 * @param pre  预设（新增时预填地址与模型名）
 */
function openProfileEditor(p, pre) {
  // 换档案必须清掉上一次「获取模型」的结果：否则 A 档案的模型列表会挂到 B 档案的编辑器里，
  // 用户以为这就是 B 的可用模型（列表和地址不是一套）。
  resetDiscovery()
  if (p) {
    editor.value = {
      open: true, id: p.id, name: p.name, provider: p.provider, purpose: profilePurpose(p), baseUrl: p.baseUrl,
      apiKey: '', // **不回填密钥**：接口本来就只给掩码，回填会让用户以为可以改
      model: p.model, note: p.note || '', hasKey: p.hasKey, keyHint: p.keyHint,
      supportsImages: p.supportsImages ?? null,
      jsonPrefill: p.jsonPrefill ?? null,
    }
  } else {
    editor.value = {
      open: true, id: '', name: pre ? pre.name : '新档案', provider: pre ? pre.provider : 'custom', purpose: profilePurpose(pre),
      baseUrl: pre ? pre.baseUrl : '', apiKey: '', model: pre ? pre.model : '',
      note: pre ? pre.note : '', hasKey: false, keyHint: '',
      supportsImages: pre?.supportsImages === true,
      jsonPrefill: pre?.jsonPrefill === true,
    }
  }
  nextTick(() => profileNameInput.value?.focus())
}

function addEmbeddingProfile() {
  openProfileEditor(null, { name: '向量嵌入', provider: 'custom', purpose: 'embedding', baseUrl: '', model: '' })
}

function addModelProfile() {
  if (modelGroup.value === 'embedding') return addEmbeddingProfile()
  if (modelGroup.value === 'ocr') {
    const preset = presets.value.find(item => item.provider === 'ppstructure' && profilePurpose(item) === 'ocr')
      || { provider: 'ppstructure', model: 'PP-StructureV3' }
    return openProfileEditor(null, { ...preset, purpose: 'ocr', name: '新 OCR 档案', baseUrl: '' })
  }
  openProfileEditor(null, null)
}

function changeModelGroup(group) {
  modelGroup.value = group
  editor.value.open = false
  resetDiscovery()
}

function changeEditorPurpose() {
  resetDiscovery()
  if (!editorProviders.value.some(preset => preset.provider === editor.value.provider)) {
    const preset = editor.value.purpose === 'ocr' ? editorProviders.value[0] : null
    editor.value.provider = preset?.provider || 'custom'
    editor.value.model = preset?.model || ''
  }
}

function changeEditorProvider() {
  resetDiscovery()
  if (editor.value.purpose === 'ocr' && editorOcrProvider.value) editor.value.model = editorOcrProvider.value.model
}

async function saveProfile(useOcrProfile = false) {
  const e = editor.value
  if (!e.name.trim() || !e.baseUrl.trim() || !e.model.trim()) {
    ElMessage.warning('名称、Base URL、模型名都要填')
    return
  }
  savingProfile.value = true
  try {
    const previous = profiles.value.find(p => p.id === e.id)
    const embeddingChanged = embeddingProfileSpaceChanged(previous, e, embeddingTarget.value)
    const assignment = useOcrProfile ? editorOcrRoute.value : null
    const body = profileSaveBody(e)
    const saved = e.id ? await modelApi.updateProfile(e.id, body) : await modelApi.createProfile(body)
    const id = e.id || saved?.id
    modelGroup.value = profilePurpose(e)
    editor.value.open = false
    await loadRouting()
    if (assignment && id && assignment.target !== id) {
      if (!await setTaskTarget(assignment, id, true)) notifyModelConfigurationChanged()
      return
    }
    notifyModelConfigurationChanged()
    if (embeddingChanged) { await refreshMaintenanceStatus(); if (!settingsDisposed) ElMessage.info('嵌入配置已更新；' + embeddingMaintenanceHint.value) }
    else ElMessage.success('模型档案已保存')
  } catch (err) {
    /* 拦截器已提示 */
  } finally {
    savingProfile.value = false
  }
}

/** 连通性探测：真实发一次请求，把失败原因与提示直接告诉用户 */
async function probeProfile(p) {
  probingId.value = p.id
  try {
    const r = await modelApi.testProfile(p.id)
    if (r.ok) {
      const dimension = profilePurpose(p) === 'embedding' && r.dimension ? ` · ${r.dimension} 维` : ''
      ElMessage.success(r.validatedOnly ? `${p.name} · ${r.message}` : `${p.name} · ${r.message}（${r.ms}ms${dimension}）`)
    } else {
      ElMessage.error(`${p.name} 连不上：${r.message}${r.hint ? '　→ ' + r.hint : ''}`)
    }
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    probingId.value = ''
  }
}

async function activateProfile(p) {
  if (profilePurpose(p) !== 'chat') return
  try {
    await modelApi.activateProfile(p.id)
    ElMessage.success(`已把「${p.name}」设为对话默认`)
    await loadRouting()
    notifyModelConfigurationChanged()
  } catch (e) {
    /* 拦截器已提示 */
  }
}

async function removeProfile(p) {
  if (!canRemoveProfile(p, profiles.value)) return
  try {
    const consequence = profilePurpose(p) === 'ocr' ? '使用此档案的 OCR 任务会变为未配置。' : profilePurpose(p) === 'embedding'
      ? '使用此档案的向量嵌入会变为未配置，关键词检索仍可用。选择其他服务或模型后，' + embeddingMaintenanceHint.value
      : '指向它的对话任务会回退到默认对话配置。'
    await ElMessageBox.confirm(
      `删除档案「${p.name}」？${consequence}密钥一并删除且不可恢复。`,
      '删除模型档案',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await modelApi.removeProfile(p.id)
    ElMessage.success('已删除')
    await loadRouting()
    notifyModelConfigurationChanged()
  } catch (e) {
    /* 拦截器已提示 */
  }
}

async function migrateProfiles() {
  try {
    const r = await modelApi.migrate()
    if (r.created > 0) {
      ElMessage.success(`已把原有配置迁移为 ${r.created} 个档案`)
    } else {
      ElMessage.info('没有可迁移的旧配置（或已经有档案了）')
    }
    await loadRouting()
    notifyModelConfigurationChanged()
  } catch (e) {
    /* 拦截器已提示 */
  }
}

/**
 * 生成参数跟随选中的大语言模型档案，修改后立即保存。
 *
 * 为什么不是全局一组参数、也不是重复填地址密钥：参数的最优值**跟着模型走** ——
 * 本地小模型要更小的输出上限，思考型模型下发温度会被忽略，机械任务要关掉思考才快。
 */
const paramProfile = ref('')
const param = ref({ maxTokens: null, temperature: null, thinking: '', reasoningEffort: '' })
const paramTesting = ref(false)

const paramProfileActive = computed(
  () => !!paramProfile.value && paramProfile.value === profiles.value.find((p) => p.active)?.id,
)
const paramProfileHint = computed(() => {
  const p = profiles.value.find((x) => x.id === paramProfile.value)
  if (!p) {
    return '添加大语言模型档案后即可设置生成参数。'
  }
  return `${providerLabel(p.provider)} · ${p.baseUrl} · ${p.model}` + (p.hasKey ? ` · 密钥 ${p.keyHint}` : ' · 未配置密钥')
})
/** 思考是否开着（决定强度可选、温度是否生效） */
const paramThinkingOn = computed(() => param.value.thinking === 'enabled')
const paramTempAllowed = computed(() => param.value.thinking !== 'enabled')

/** 把某个档案的参数读进编辑区 */
function loadParamOf(id) {
  const p = chatProfileOptions.value.find((x) => x.id === id)
  param.value = {
    maxTokens: p?.maxTokens ?? null,
    temperature: p?.temperature ?? null,
    thinking: p?.thinking || '',
    reasoningEffort: p?.reasoningEffort || '',
  }
}

/** 保存单个参数到所选档案（空值 = 清除 = 跟随全局默认） */
async function saveParam(key, value) {
  if (!chatProfileOptions.value.some(p => p.id === paramProfile.value)) {
    ElMessage.warning('先选一个对话模型档案')
    return
  }
  try {
    await modelApi.updateProfile(paramProfile.value, { [key]: value === null || value === undefined ? '' : value })
    await loadRouting()
    loadParamOf(paramProfile.value)
    ElMessage.success('已保存到该档案')
  } catch (e) {
    /* 拦截器已提示 */
  }
}

async function activateParamProfile() {
  if (!chatProfileOptions.value.some(p => p.id === paramProfile.value)) return
  try {
    await modelApi.activateProfile(paramProfile.value)
    await loadRouting()
    ElMessage.success('已设为对话默认档案')
    notifyModelConfigurationChanged()
  } catch (e) {
    /* 拦截器已提示 */
  }
}

/** 用该档案真实发一次最小请求，确认地址/密钥/模型名都对 */
async function testParamProfile() {
  if (!chatProfileOptions.value.some(p => p.id === paramProfile.value)) {
    return
  }
  paramTesting.value = true
  try {
    const r = await modelApi.testProfile(paramProfile.value)
    if (r.ok) {
      ElMessage.success(`${r.name}：${r.message}（${r.ms}ms）`)
    } else {
      ElMessage.error(`连不上：${r.message}${r.hint ? '　→ ' + r.hint : ''}`)
    }
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    paramTesting.value = false
  }
}

/**
 * 任务 → 设置字段名。
 *
 * <p>**优先用后端 /api/model/routing 下发的 row.field** —— 那份映射是从任务清单
 * （ModelRouting.META）派生的，加任务时只改一处。前端自己拼字符串是以前的做法，
 * 拼错/后端没登记的后果就是「设置项不支持」：2026-10 实测给「阅读器翻译」选档案时
 * 弹「切换失败：不支持的设置项: modelForTranslate」（后端字段表漏了 translate/formula）。
 * 只在后端没下发 field 时（老版本后端）才退回本地拼法，保证向后兼容。
 */
function fieldOfTask(row) {
  if (row && row.field) return row.field
  const task = (row && row.task) || row || ''
  return 'modelFor' + task.charAt(0).toUpperCase() + task.slice(1)
}

async function setTaskTarget(row, target, profileSaved = false) {
  if (row.target === target) return true
  routingBusy.value = true
  try {
    const payload = {}
    payload[fieldOfTask(row)] = target
    // 必须用 update：settingsApi 只有 get/update，写 save() 会抛 TypeError。
    // 当时那个空 catch 把它吞了 → 界面看起来"点了没反应"（实测踩到：任务分工改不动）。
    await settingsApi.update(payload)
    await loadRouting()
    notifyModelConfigurationChanged()
    if (isEmbeddingTask(row)) {
      if (target === 'disabled') ElMessage.success('已关闭向量嵌入，关键词检索仍可用')
      else { await refreshMaintenanceStatus(); if (!settingsDisposed) ElMessage.info('已切换向量嵌入；' + embeddingMaintenanceHint.value) }
    } else ElMessage.success(profileSaved ? '档案已保存并选用，下次清洗生效' : '已切换（下一次该任务生效）')
    return true
  } catch (e) {
    // 失败必须说出来：静默失败最难查（这次就是被静默吞掉才没人发现）
    ElMessage.error((profileSaved ? '档案已保存，选用失败。' : '切换失败。') + (e?.message || e))
    return false
  } finally {
    routingBusy.value = false
  }
}

const form = ref(emptyForm())
let baseline = emptyForm()
const promptSource = ref('')
const promptSources = { custom: '已保存的自定义', external: '部署配置', default: '内置默认' }
const promptDirty = computed(() => !!promptSource.value && form.value.chatPrompt !== baseline.chatPrompt)
const promptStatus = computed(() => {
  if (!promptDirty.value) return '保存后从下一轮对话生效。'
  return form.value.chatPrompt.trim()
    ? '有未保存的修改。'
    : '保存后清除自定义，沿用部署配置或内置默认。'
})

/**
 * 密钥的两个状态位。
 * 后端**不再回传明文 API Key**（只回 hasApiKey 布尔），所以输入框永远是空的：
 * - 输入框留空 且 未点清除 → 保存时不带该字段 → 已保存的密钥原样保留
 * - 输入框填了新值        → 保存时带上 → 替换密钥
 * - 点了「清除」          → 保存时发空串 → 后端删掉该行，回落到 .env
 */
const hasApiKey = ref(false)
const clearApiKey = ref(false)

// ---------- 提示词：从 .md 文件识别导入 ----------
/**
 * 对话提示词支持上传 .md 识别导入：
 * 把写好的提示词文档直接选进来，由 utils/promptFromMd
 * 剥掉说明性文字、只取要喂给模型的那一段。
 * 识别方式可随时切换（复用同一份文件内容，不必重新选文件），也能「撤销导入」还原导入前的值。
 * <p>
 * 润色 / 整合格式的提示词**不再走这条路**：它们已是 skills/&lt;id&gt;/SKILL.md 文件，
 * 由后端实时读取，界面上只做只读展示（见下方「技能」区块）。
 */
const fileInputRef = ref(null)
let importTarget = ''
/** field → { name, raw, mode, label, chars, prev } */
const promptImport = ref({ chatPrompt: null })

function pickPromptFile(field) {
  importTarget = field
  const el = fileInputRef.value
  if (!el) return
  el.value = '' // 清掉上次选择，否则连选同一个文件不触发 change
  el.click()
}

async function onPromptFile(e) {
  const file = e.target.files?.[0]
  e.target.value = ''
  const field = importTarget
  if (!file || !field) return
  let raw = ''
  try {
    raw = await file.text()
  } catch (err) {
    ElMessage.error('读取文件失败：' + (err?.message || '未知错误'))
    return
  }
  const picked = extractPromptFromMd(raw, 'auto')
  promptImport.value[field] = {
    name: file.name,
    raw,
    mode: 'auto',
    prev: form.value[field] || '', // 支持撤销导入
    ...picked,
  }
  form.value[field] = picked.text
  if (!picked.text || picked.text.trim().length < 30) {
    ElMessage.warning(`从 ${file.name} 里只识别出 ${picked.chars} 字，可能取错了部分 —— 可切换识别方式，或改用粘贴`)
  } else {
    ElMessage.success(`已从 ${file.name} 导入（${picked.label} · ${picked.chars} 字），保存后生效`)
  }
}

/** 切换识别方式：用同一份文件内容重新抽取 */
function rePromptMode(field, mode) {
  const cur = promptImport.value[field]
  if (!cur) return
  const picked = extractPromptFromMd(cur.raw, mode)
  promptImport.value[field] = { ...cur, mode, ...picked }
  form.value[field] = picked.text
}

/** 撤销导入：还原成导入前的内容 */
function undoPromptImport(field) {
  const cur = promptImport.value[field]
  if (!cur) return
  form.value[field] = cur.prev
  promptImport.value[field] = null
  ElMessage.info('已还原为导入前的内容')
}

/** 常见 OpenAI 兼容服务：一键填充地址 + 模型名（模型名以 2026-09 各家官方文档为准） */
const PRESETS = [
  { label: 'DeepSeek 官方', baseUrl: 'https://api.deepseek.com', model: 'deepseek-v4-flash' },
  { label: '阿里通义千问', baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen3.8-flash' },
  { label: '月之暗面 Kimi', baseUrl: 'https://api.moonshot.cn/v1', model: 'kimi-k3' },
  { label: '智谱 GLM', baseUrl: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-5.3-flash' },
  { label: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: 'gpt-5.6-luna' },
  { label: 'Google Gemini', baseUrl: 'https://generativelanguage.googleapis.com/v1beta/openai', model: 'gemini-3.8-flash' },
  { label: '硅基流动', baseUrl: 'https://api.siliconflow.cn/v1', model: 'deepseek-ai/DeepSeek-V4-Pro' },
  { label: '本地 Ollama', baseUrl: 'http://localhost:11434/v1', model: 'qwen3:8b' },
]

/**
 * 全量模型名（分组）。
 * 名称与能力说明以 2026-09 各厂商官方文档为准；DeepSeek 已把「思考」由独立模型
 * 改成请求参数，所以 v4 只有 flash / pro 两个主 ID。
 */
const MODEL_GROUPS = [
  {
    label: 'DeepSeek 官方（api.deepseek.com）',
    options: [
      { value: 'deepseek-flash', label: 'deepseek-flash · 快、便宜（官方主推，推荐）' },
      { value: 'deepseek-v4-pro', label: 'deepseek-v4-pro · 旗舰，复杂推理 / Agent' },
      { value: 'deepseek-reasoner', label: 'deepseek-reasoner · 旧名，仍可用；默认开思考' },
      { value: 'deepseek-chat', label: 'deepseek-chat · 旧名，仍可用；默认不开思考' },
      { value: 'deepseek-v4-flash', label: 'deepseek-v4-flash · 别名，等价 deepseek-flash' },
      { value: 'deepseek-v4-flash-vision-exp', label: 'deepseek-v4-flash-vision-exp · 别名，支持图片输入' },
    ],
  },
  {
    label: '阿里通义千问（DashScope）',
    options: [
      { value: 'qwen3.8-max', label: 'qwen3.8-max · 旗舰，推理+视觉' },
      { value: 'qwen3.8-flash', label: 'qwen3.8-flash · 均衡，推理+视觉' },
      { value: 'qwen3.7-max', label: 'qwen3.7-max · 上一代旗舰' },
      { value: 'qwen3.7-plus', label: 'qwen3.7-plus · 性价比' },
      { value: 'qwen3.6-flash', label: 'qwen3.6-flash · 轻量' },
      { value: 'qwen-long', label: 'qwen-long · 超长文档' },
    ],
  },
  {
    label: '月之暗面 Kimi',
    options: [
      { value: 'kimi-k3', label: 'kimi-k3 · 2.8T 旗舰，原生视觉，长周期任务' },
      { value: 'kimi-k2.7-code', label: 'kimi-k2.7-code · 代码特化' },
      { value: 'kimi-k2.6', label: 'kimi-k2.6 · 上一代主力' },
      { value: 'kimi-latest', label: 'kimi-latest · 跟随最新稳定版' },
    ],
  },
  {
    label: '智谱 GLM',
    options: [
      { value: 'glm-5.3', label: 'glm-5.3 · 旗舰，编程/安全专项' },
      { value: 'glm-5.3-flash', label: 'glm-5.3-flash · 轻量多模态，性价比高' },
      { value: 'glm-5.2', label: 'glm-5.2 · 上一代旗舰' },
      { value: 'glm-5', label: 'glm-5 · 稳定版' },
    ],
  },
  {
    label: 'OpenAI',
    options: [
      { value: 'gpt-5.6-sol', label: 'gpt-5.6-sol · 旗舰，最强推理' },
      { value: 'gpt-5.6-terra', label: 'gpt-5.6-terra · 主力，均衡' },
      { value: 'gpt-5.6-luna', label: 'gpt-5.6-luna · 轻量，高频便宜' },
      { value: 'gpt-5.5', label: 'gpt-5.5 · 上一代旗舰' },
    ],
  },
  {
    label: 'Anthropic Claude（需 OpenAI 兼容中转）',
    options: [
      { value: 'claude-sonnet-5', label: 'claude-sonnet-5 · 主力，性价比' },
      { value: 'claude-opus-5', label: 'claude-opus-5 · 旗舰，编码强' },
      { value: 'claude-opus-4-8', label: 'claude-opus-4-8 · 上一代旗舰' },
      { value: 'claude-haiku-4-5', label: 'claude-haiku-4-5 · 轻量低延迟' },
    ],
  },
  {
    label: 'Google Gemini',
    options: [
      { value: 'gemini-3.8-flash', label: 'gemini-3.8-flash · 高吞吐，Agent' },
      { value: 'gemini-3.6-flash', label: 'gemini-3.6-flash · 主力' },
      { value: 'gemini-3.5-flash', label: 'gemini-3.5-flash · 可调思考等级' },
      { value: 'gemini-3.5-flash-lite', label: 'gemini-3.5-flash-lite · 超轻量' },
    ],
  },
  {
    label: 'xAI Grok',
    options: [
      { value: 'grok-4.6', label: 'grok-4.6 · 中端，编码性价比高' },
      { value: 'grok-4.5', label: 'grok-4.5 · 上一代' },
    ],
  },
  {
    label: '其他',
    options: [
      { value: 'MiniMax-M2.5', label: 'MiniMax-M2.5 · MiniMax 旗舰' },
      { value: 'hy4-preview', label: 'hy4-preview · 腾讯混元 Hy4（770B）' },
      { value: 'hy3', label: 'hy3 · 腾讯混元 Hy3' },
    ],
  },
  {
    label: '已失效（调用会返回 400，仅用于识别错误配置）',
    options: [
      { value: 'deepseek-v4-pro-0813', label: 'deepseek-v4-pro-0813 · 带日期的快照名，官方已不收', disabled: true },
      { value: 'deepseek-v4-flash-0731', label: 'deepseek-v4-flash-0731 · 带日期的快照名，官方已不收', disabled: true },
      { value: 'deepseek-v3.2', label: 'deepseek-v3.2 · 已不在官方支持列表', disabled: true },
      { value: 'deepseek-v3', label: 'deepseek-v3 · 已不在官方支持列表', disabled: true },
      { value: 'gpt-4o-mini', label: 'gpt-4o-mini · 旧版 GPT-4 系列', disabled: true },
    ],
  },
]

/**
 * 旧名 → 建议替换成的新名。
 * 这些旧名目前**仍然可用**（DeepSeek 侧仍做路由），只是不再是官方文档里的主名，
 * 所以这里只做提示 + 一键替换，绝不静默改写用户已保存的配置——
 * 因为 deepseek-chat 与 deepseek-flash 的「思考默认开/关」并不相同，静默替换会改变行为。
 */
const LEGACY_MODEL_HINTS = {
  'deepseek-chat': 'deepseek-flash',
  'deepseek-reasoner': 'deepseek-flash',
  'deepseek-v4-flash': 'deepseek-flash',
}

/** 实测会直接 400 的模型名（DeepSeek 官方端点明确返回「不支持」） */
const DEAD_MODELS = [
  'deepseek-v4', 'deepseek-flash-0731', 'deepseek-v4-pro-0813',
  'deepseek-v4-flash-0731', 'deepseek-v3.2', 'deepseek-v3',
]

/**
 * 天生带思考的模型前缀（思考默认开启）。
 * 与后端 DeepSeekClient.THINKING_ON_BY_DEFAULT 保持一致。
 * 注意 deepseek-chat 不在其中——它是历史遗留的「非思考」通道。
 */
const THINKING_ON_BY_DEFAULT = [
  'deepseek-reasoner', 'deepseek-flash', 'deepseek-v4',
  'kimi-k3', 'kimi-k2.7', 'kimi-k2.6', 'kimi-latest',
  'glm-5', 'qwen3.8', 'qwen3.7', 'qwen3.6', 'qwq',
  'gpt-5', 'gpt-6', 'o1', 'o3', 'o4',
  'claude-', 'gemini-3', 'gemini-2.5', 'grok-4',
]

/** 完全不能带 temperature 的模型（思考无法关闭，官方要求不下发采样参数） */
const TEMPERATURE_FORBIDDEN = [
  'kimi-k3', 'kimi-k2.7', 'kimi-k2.6', 'kimi-latest',
  'glm-5', 'qwen3.8', 'qwen3.7', 'qwen3.6', 'qwq',
  'gpt-5', 'gpt-6', 'o1', 'o3', 'o4',
  'claude-', 'gemini-3', 'gemini-2.5', 'grok-4',
]

const startsWithAny = (m, list) =>
  list.some((p) => (m || '').trim().toLowerCase().startsWith(p))

const isThinkingModel = (m) => startsWithAny(m, THINKING_ON_BY_DEFAULT)

/** 旧名提示（有值才提示） */
const legacyReplacement = computed(
  () => LEGACY_MODEL_HINTS[(form.value.model || '').trim().toLowerCase()] || '',
)

/** 该模型名是否已被官方拒收 */
const modelIsDead = computed(
  () => DEAD_MODELS.includes((form.value.model || '').trim().toLowerCase()),
)

/** 本次请求思考模式是否开启（自动 = 由模型决定） */
const thinkingOn = computed(() => {
  const t = (form.value.thinking || '').trim()
  if (t === 'enabled') return true
  if (t === 'disabled') return false
  return isThinkingModel(form.value.model)
})

/** 温度是否真的会被服务端采纳（与后端判定一致） */
const tempAllowed = computed(
  () => !thinkingOn.value && !startsWithAny(form.value.model, TEMPERATURE_FORBIDDEN),
)

/** 温度滑块：以数字双向绑定 form.temperature（字符串，便于与后端统一 diff） */
const tempNum = computed({
  get: () => {
    const n = Number(form.value.temperature)
    return Number.isFinite(n) ? n : 0.4
  },
  set: (v) => {
    form.value.temperature = String(v)
  },
})

function applyPreset(label) {
  const p = PRESETS.find((x) => x.label === label)
  if (!p) return
  form.value.baseUrl = p.baseUrl
  form.value.model = p.model
  ElMessage.success(`已填入「${p.label}」的地址与模型，记得填 API Key 再保存`)
}

/** 一键把旧模型名换成现行主名（旧名仍可用，只是不再推荐） */
function fixLegacyModel() {
  if (!legacyReplacement.value) return
  if (modelIsDead.value) return
  const old = form.value.model
  form.value.model = legacyReplacement.value
  ElMessage.success(`已把 ${old} 换成 ${legacyReplacement.value}`)
}

/** 把后端返回的生效值和来源同步到表单。 */
function applySnapshot(s) {
  const next = emptyForm()
  for (const k of AI_FIELDS) next[k] = s[k] == null ? '' : String(s[k])
  // 后端返回的是布尔，面板里用 '1'/'0' 与其它字段保持同一种形状（都是字符串）
  next.webEnabled = s.webEnabled ? '1' : '0'
  form.value = next
  baseline = { ...next }
  promptSource.value = s.chatPromptSource || (s.chatOverridden ? 'custom'
    : s.chatPrompt === s.defaults?.chatPrompt ? 'default' : 'external')
  hasApiKey.value = !!s.hasApiKey
  clearApiKey.value = false
}

// ---------- 分类 / 标签管理 ----------
const categories = ref([])
const tags = ref([])
const catLoading = ref(false)
const tagLoading = ref(false)

// ---------- 技能（润色 / 整理格式的提示词） ----------
const skills = ref([])
const skillsLoading = ref(false)

/** 技能服务于哪个按钮（后端固定映射：润色 → markdown-polish，整理格式 → markdown-beautify） */
const SKILL_USAGE = {
  polish: 'AI 润色',
  format: '整理格式',
}
function skillUsage(appliesTo) {
  return SKILL_USAGE[appliesTo] || appliesTo || '未指定'
}

async function loadSkills() {
  skillsLoading.value = true
  try {
    const r = await aiApi.skills()
    skills.value = r?.skills || []
  } catch (e) {
    skills.value = []
  } finally {
    skillsLoading.value = false
  }
}

/**
 * 上传技能：选一个 .md/.txt 覆盖 skills/<id>/SKILL.md。
 * - 「替换」按钮 → 带上该技能 id；「上传技能」按钮 → id 为空，需填新技能名（即新建）
 * - 识别方式默认「整体导入」：技能文件本身就含 frontmatter，不能像导入提示词那样默认去抽取，
 *   否则会把 frontmatter 一起剥掉、元数据（applies_to / min_ratio）就丢了
 */
const skillFileRef = ref(null)
const skillImport = ref(null)
const skillSaving = ref(false)

function pickSkillFile(skillId) {
  skillImport.value = { id: skillId || '', name: '', raw: '', mode: 'whole', chars: 0, newId: '' }
  const el = skillFileRef.value
  if (!el) return
  el.value = '' // 清掉上次选择，否则连选同一个文件不触发 change
  el.click()
}

async function onSkillFile(e) {
  const file = e.target.files?.[0]
  e.target.value = ''
  if (!file) {
    skillImport.value = null
    return
  }
  let raw = ''
  try {
    raw = await file.text()
  } catch (err) {
    ElMessage.error('读取文件失败：' + (err?.message || '未知错误'))
    return
  }
  const cur = skillImport.value || { id: '', newId: '' }
  skillImport.value = { ...cur, name: file.name, raw, mode: 'whole', chars: raw.length }
}

/** 按当前识别方式算出真正要写入的正文（供预览字数） */
function skillText(it) {
  if (!it) return ''
  if (it.mode === 'whole') return it.raw
  return extractPromptFromMd(it.raw, it.mode).text
}

function reSkillMode(mode) {
  const it = skillImport.value
  if (!it) return
  it.mode = mode
  it.chars = skillText({ ...it, mode }).length
}

async function confirmSkillUpload() {
  const it = skillImport.value
  if (!it) return
  const id = (it.id || it.newId || '').trim().toLowerCase()
  if (!id) {
    ElMessage.warning('请先填技能名')
    return
  }
  if (!/^[a-z0-9][a-z0-9._-]*$/.test(id)) {
    ElMessage.warning('技能名只能用小写字母、数字、点、下划线、连字符')
    return
  }
  const content = skillText(it)
  if (!content.trim()) {
    ElMessage.warning('文件内容为空')
    return
  }
  skillSaving.value = true
  try {
    await aiApi.saveSkill(id, { content })
    ElMessage.success(`已写入 skills/${id}/SKILL.md，立即生效`)
    skillImport.value = null
    await loadSkills()
  } catch (e) {
    // 失败原因（技能名非法 / 内容为空等）由请求拦截器统一弹出
  } finally {
    skillSaving.value = false
  }
}

// 外观只读取本地偏好；首次进入其它分组时才加载后端设置，每次打开最多加载一次。
let settingsLoadedThisOpen = false
let settingsLoadTicket = 0
watch([visible, () => props.initialPane], ([open, target]) => {
  if (open) {
    if (PANES.some(section => section.id === target)) pane.value = target
    if (target === 'model' && !editor.value.open) modelGroup.value = 'chat'
    activeTab.value = 'ai'
    presetLabel.value = ''
  } else {
    settingsLoadedThisOpen = false
    settingsLoadTicket++
    promptSource.value = ''
    resetDiscovery()
  }
}, { immediate: true })

watch([visible, pane], ([open, section]) => {
  if (!open || ['appearance', 'model-usage', 'cli'].includes(section) || settingsLoadedThisOpen) return
  settingsLoadedThisOpen = true
  load()
  loadCategories()
  loadTags()
  loadSkills()
  loadRouting()
  refreshMaintenanceStatus()
}, { immediate: true })

async function load() {
  const ticket = ++settingsLoadTicket
  loading.value = true
  // 每次打开设置都清掉上一次的导入提示（重新加载后内容已经变了）
  promptImport.value = { chatPrompt: null }
  skillImport.value = null
  try {
    const s = await settingsApi.get()
    if (ticket !== settingsLoadTicket) return
    applySnapshot(s)
    const st = await aiApi.status().catch(() => null)
    if (ticket === settingsLoadTicket) configuredModel.value = st?.model || ''
  } catch {
    // The request interceptor reports the error. The prompt pane offers a retry.
  } finally {
    if (ticket === settingsLoadTicket) loading.value = false
  }
}

async function save() {
  saving.value = true
  try {
    const payload = {}
    for (const k of AI_FIELDS) {
      if (k === 'apiKey') continue // 密钥单独处理，见下
      if (form.value[k] !== baseline[k]) payload[k] = form.value[k]
    }
    // 密钥三态：填了新值=替换；点了清除=发空串（后端删行）；都没动=不带该字段（保留原密钥）
    if (form.value.apiKey) {
      payload.apiKey = form.value.apiKey
    } else if (clearApiKey.value) {
      payload.apiKey = ''
    }
    if (Object.keys(payload).length === 0) {
      ElMessage.info('没有需要保存的修改')
      return
    }
    applySnapshot(await settingsApi.update(payload))
    if ('chatPrompt' in payload) promptImport.value.chatPrompt = null
    const st = await aiApi.status().catch(() => null)
    configuredModel.value = st?.model || ''
    ElMessage.success('chatPrompt' in payload ? '提示词已保存，从下一轮对话生效' : '设置已保存，即时生效')
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

/** 清除已保存的密钥：只打标记，真正删除发生在点「保存」时（发空串） */
function clearSavedKey() {
  clearApiKey.value = true
  form.value.apiKey = ''
  ElMessage.info('保存后将清除已保存的密钥，回落到后端 .env 里的密钥')
}

/** 用当前表单值（含未保存的改动）发一次极短请求，验证地址/密钥/模型是否可用 */
async function testConn() {
  testing.value = true
  try {
    const msg = await aiApi.test({
      baseUrl: form.value.baseUrl,
      apiKey: form.value.apiKey,
      model: form.value.model,
      maxTokens: form.value.maxTokens,
      temperature: form.value.temperature,
      thinking: form.value.thinking,
      reasoningEffort: form.value.reasoningEffort,
    })
    ElMessage.success({ message: msg, duration: 6000, showClose: true })
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    testing.value = false
  }
}

async function resetAll() {
  try {
    await ElMessageBox.confirm(
      '清除通用 AI 参数、联网开关和对话提示词的自定义设置？'
      + (hasApiKey.value ? '已保存的通用 API Key 也会被清除，之后使用部署配置中的密钥。' : ''),
      '恢复通用 AI 默认设置',
      { type: 'warning', confirmButtonText: '恢复默认', confirmButtonClass: 'el-button--danger' },
    )
  } catch {
    return
  }
  saving.value = true
  try {
    const blank = {}
    for (const k of AI_FIELDS) blank[k] = ''
    applySnapshot(await settingsApi.update(blank))
    promptImport.value.chatPrompt = null
    presetLabel.value = ''
    ElMessage.success('已全部恢复默认')
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

function setPromptDraft(text) {
  form.value.chatPrompt = text
  promptImport.value.chatPrompt = null
}

// ---------- 分类管理 ----------
async function loadCategories() {
  catLoading.value = true
  try {
    categories.value = await categoryApi.tree()
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    catLoading.value = false
  }
}

/** 新增根分类或子分类 */
async function addCategory(parentId = 0) {
  const parent = parentId ? findCat(categories.value, parentId) : null
  const { value } = await ElMessageBox.prompt(
    parent ? `新建「${parent.name}」的子分类：` : '新建顶级分类：',
    '新增分类',
    { inputPlaceholder: '分类名称', inputValidator: (v) => !!v?.trim() || '名称不能为空' },
  )
  await categoryApi.add({ name: value.trim(), parentId })
  ElMessage.success('分类已创建')
  loadCategories()
  notifyMetaChanged()
}

/** 重命名分类 */
async function renameCategory(row) {
  const { value } = await ElMessageBox.prompt('新的分类名称：', '重命名分类', {
    inputValue: row.name,
    inputValidator: (v) => !!v?.trim() || '名称不能为空',
  })
  await categoryApi.update(row.id, { name: value.trim() })
  ElMessage.success('已重命名')
  loadCategories()
  notifyMetaChanged()
}

/** 删除分类（有子分类时后端拒绝；其下内容自动变为未分类） */
async function removeCategory(row) {
  await ElMessageBox.confirm(
    `删除分类「${row.name}」？其下笔记/速查卡/资料将变为「未分类」。`,
    '删除分类',
    { type: 'warning', confirmButtonText: '删除', confirmButtonClass: 'el-button--danger' },
  )
  const r = await categoryApi.remove(row.id)
  ElMessage.success(`已删除分类${r?.affectedNotes ? `，${r.affectedNotes} 条内容已移到未分类` : ''}`)
  loadCategories()
  notifyMetaChanged()
}

function findCat(nodes, id) {
  for (const n of nodes || []) {
    if (n.id === id) return n
    const hit = findCat(n.children, id)
    if (hit) return hit
  }
  return null
}

// ---------- 标签管理 ----------
async function loadTags() {
  tagLoading.value = true
  try {
    tags.value = await tagApi.list()
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    tagLoading.value = false
  }
}

async function addTag() {
  const { value } = await ElMessageBox.prompt('新标签名称：', '新增标签', {
    inputPlaceholder: '标签名',
    inputValidator: (v) => !!v?.trim() || '名称不能为空',
  })
  await tagApi.add(value.trim())
  ElMessage.success('标签已创建')
  loadTags()
  notifyMetaChanged()
}

async function renameTag(row) {
  const { value } = await ElMessageBox.prompt('新的标签名称：', '重命名标签', {
    inputValue: row.name,
    inputValidator: (v) => !!v?.trim() || '名称不能为空',
  })
  await tagApi.rename(row.id, value.trim())
  ElMessage.success('已重命名')
  loadTags()
  notifyMetaChanged()
}

/** 删除标签（会从所有笔记上移除） */
async function removeTag(row) {
  await ElMessageBox.confirm(
    row.useCount > 0
      ? `删除标签「${row.name}」？它正被 ${row.useCount} 篇笔记使用，删除后将从这些笔记上移除。`
      : `删除标签「${row.name}」？`,
    '删除标签',
    { type: 'warning', confirmButtonText: '删除', confirmButtonClass: 'el-button--danger' },
  )
  const r = await tagApi.remove(row.id)
  ElMessage.success(`已删除标签${r?.affectedNotes ? `，已从 ${r.affectedNotes} 篇笔记移除` : ''}`)
  loadTags()
  notifyMetaChanged()
}

/** 通知其它页面：分类/标签已变化（用于刷新下拉框等） */
function notifyMetaChanged() {
  window.dispatchEvent(new CustomEvent('lh-meta-changed'))
}
</script>
<template>
  <el-dialog v-model="visible" width="1120px" align-center destroy-on-close class="settings-dialog">
    <template #header="{ titleId }">
      <span :id="titleId" class="settings-title">
        <el-icon aria-hidden="true"><Setting /></el-icon>
        设置
      </span>
    </template>
    <div class="settings-body">
      <nav class="settings-nav" aria-label="设置分组">
        <button
          v-for="section in PANES"
          :key="section.id"
          type="button"
          class="nav-item"
          :class="{ on: pane === section.id }"
          :aria-current="pane === section.id ? 'true' : undefined"
          @click="pane = section.id"
        >
          <el-icon aria-hidden="true"><component :is="section.icon" /></el-icon>
          <span>{{ section.name }}</span>
        </button>
      </nav>
      <div class="settings-nav-mobile">
        <el-select v-model="pane" aria-label="设置分组">
          <template #prefix>
            <el-icon aria-hidden="true"><component :is="currentPane.icon" /></el-icon>
          </template>
          <el-option v-for="section in PANES" :key="section.id" :value="section.id" :label="section.name" />
        </el-select>
      </div>

      <div ref="paneScroll" class="settings-pane" role="region" :aria-label="currentPane.name" tabindex="0">
        <header v-if="pane !== 'knowledge'" class="settings-page-heading">
          <h2 ref="paneHeading" class="settings-page-title" tabindex="-1">{{ currentPane.name }}</h2>
          <p v-if="pane === 'appearance'">外观偏好保存在当前浏览器，更改立即生效。</p>
          <p v-else-if="pane === 'prompt'" id="chat-prompt-purpose">用于 LearnHub 智能体的每轮对话，设定讲解方式、回答格式和工具使用规则。</p>
          <p v-else-if="pane === 'cli'">终端和 LearnHub 智能体共用应用命令目录。</p>
        </header>
        <div v-if="pane === 'appearance'" class="appearance-pane">
          <section class="sec">
            <h3 class="sec-title">界面皮肤</h3>
            <el-radio-group :model-value="skin" class="appearance-skins" aria-label="界面皮肤" @update:model-value="setSkin">
              <el-radio v-for="option in APPEARANCE_SKINS" :key="option.id" :value="option.id" class="appearance-skin">
                <span
                  class="skin-preview"
                  :class="[`skin-preview--${option.id}`, { 'preview-dark': isDark }]"
                  aria-hidden="true"
                >
                  <span class="skin-preview-window">
                    <span class="skin-preview-sidebar"></span>
                    <span class="skin-preview-paper"></span>
                  </span>
                  <span v-if="option.id === 'firefly'" class="skin-preview-pet"></span>
                </span>
                <span class="skin-caption">
                  <strong>{{ option.name }}</strong>
                  <span>{{ option.detail }}</span>
                </span>
              </el-radio>
            </el-radio-group>
          </section>
          <section class="sec">
            <h3 class="sec-title">显示模式</h3>
            <el-radio-group :model-value="themeMode" class="appearance-modes" aria-label="显示模式" @update:model-value="setThemeMode">
              <el-radio-button value="auto"><el-icon aria-hidden="true"><Monitor /></el-icon>跟随系统</el-radio-button>
              <el-radio-button value="light"><el-icon aria-hidden="true"><Sunny /></el-icon>浅色</el-radio-button>
              <el-radio-button value="dark"><el-icon aria-hidden="true"><Moon /></el-icon>深色</el-radio-button>
            </el-radio-group>
          </section>
          <section class="sec appearance-toggle">
            <div>
              <h3 class="sec-title"><label for="appearance-note-selection-toolbar">笔记选区浮动工具栏</label></h3>
              <p id="note-selection-toolbar-hint" class="hint">在笔记中选中文字时，显示格式和 AI 快捷操作。关闭后仍可使用顶部工具栏。</p>
            </div>
            <el-switch
              id="appearance-note-selection-toolbar"
              aria-describedby="note-selection-toolbar-hint"
              :model-value="noteSelectionToolbarVisible"
              @update:model-value="setNoteSelectionToolbarVisible"
            />
          </section>
          <section class="sec appearance-toggle launcher-option">
            <div>
              <h3 class="sec-title"><label for="appearance-agent-launcher">智能体快捷入口</label></h3>
              <p id="launcher-hint" class="hint">显示在顶部工具栏和弹窗右侧。隐藏后仍可从主导航打开智能体。</p>
            </div>
            <el-switch
              id="appearance-agent-launcher"
              aria-describedby="launcher-hint"
              :model-value="agentLauncherVisible"
              @update:model-value="setAgentLauncherVisible"
            />
          </section>
        </div>
        <KnowledgeSettingsPanel
          v-if="knowledgeMounted"
          v-show="pane === 'knowledge'"
          ref="knowledgePanel"
          :active="visible && pane === 'knowledge'"
          :profiles="profiles"
          :routing="routing.table"
          :routing-busy="routingBusy"
          @state="knowledgeState = $event"
          @set-target="setTaskTarget"
          @open-models="openModelSettings"
        />
        <ModelUsagePanel v-if="visible && pane === 'model-usage'" />
        <div v-show="pane === 'model'">
          <el-radio-group :model-value="modelGroup" class="model-groups" aria-label="模型类别" @change="changeModelGroup">
            <el-radio-button v-for="group in MODEL_PROFILE_GROUPS" :key="group.id" :value="group.id">{{ group.label }}</el-radio-button>
          </el-radio-group>
          <section class="sec">
            <h3 class="sec-title">模型配置档案</h3>
            <p v-if="modelGroup === 'chat'" class="hint net-hint">可启用一个档案作为默认对话模型，也可为后台任务分别指定档案。</p>
            <p v-else-if="modelGroup === 'embedding'" class="hint net-hint">向量模型用于生成检索向量。{{ embeddingMaintenanceHint }}</p>
            <p v-else class="hint net-hint">从服务模板新建档案，填写当前实例能访问的地址及所需的 API Key。</p>

            <div v-for="p in groupProfiles" :key="p.id" class="profile-row" :class="{ 'profile-active': p.active || assignedOcrProfiles.has(p.id) }">
              <div class="profile-main">
                <b class="profile-name">{{ p.name }}</b>
                <span v-if="assignedOcrProfiles.has(p.id)" class="badge badge-ok">当前使用</span>
                <span v-else-if="p.active" class="badge badge-ok">对话默认</span>
                <span
                  v-if="missingKey(p)"
                  class="badge badge-warn"
                >缺密钥</span>
                <span class="hint profile-meta">
                  {{ providerLabel(p.provider) }} · {{ p.model }}
                  <template v-if="profilePurpose(p) === 'chat' && p.supportsImages === true"> · 支持图片</template>
                  <template v-if="p.hasKey"> · 密钥 {{ p.keyHint }}</template>
                  <template v-else-if="modelGroup !== 'ocr'"> · 未配置密钥</template>
                </span>
                <span v-if="modelGroup === 'ocr' && p.baseUrl" class="hint profile-meta profile-endpoint">{{ p.baseUrl }}</span>
              </div>
              <div class="profile-acts">
                <el-button size="small" @click="openProfileEditor(p)">编辑</el-button>
                <el-button size="small" :loading="probingId === p.id" @click="probeProfile(p)">{{ p.provider === 'deepseek_ocr' && profilePurpose(p) === 'ocr' ? '检查配置' : '测试连接' }}</el-button>
                <el-button v-if="profilePurpose(p) === 'chat'" size="small" :disabled="p.active" @click="activateProfile(p)">启用</el-button>
                <el-button size="small" text type="danger" :disabled="!canRemoveProfile(p, profiles)" @click="removeProfile(p)">删除</el-button>
              </div>
            </div>
            <p v-if="!groupProfiles.length" class="hint">{{ modelGroup === 'ocr' ? '尚未保存 OCR 档案。' : '此类别尚无自定义档案。' }}</p>

            <div class="preset-chips">
              <el-button type="primary" :icon="Plus" size="small" @click="addModelProfile">{{ modelGroup === 'ocr' ? '新增 OCR 档案' : '新增档案' }}</el-button>
              <button v-for="pre in groupPresets" :key="pre.provider + pre.name" type="button" class="preset-chip"
                      @click="openProfileEditor(null, pre)">
                <Plus aria-hidden="true" />{{ pre.name }}
              </button>
              <button v-if="modelGroup === 'chat'" type="button" class="preset-chip preset-migrate" @click="migrateProfiles">
                迁移旧配置
              </button>
            </div>
          </section>

          <!-- 档案编辑器：新增/编辑共用 -->
          <section v-if="editor.open" class="sec profile-editor">
            <h3 class="sec-title">{{ editor.id ? '编辑档案' : '新增档案' }}</h3>
            <div class="form-grid">
              <label class="fl" for="model-profile-name">名称</label>
              <el-input ref="profileNameInput" id="model-profile-name" v-model="editor.name" placeholder="输入档案名称" />
              <label class="fl">用途</label>
              <div>
                <el-radio-group v-model="editor.purpose" aria-label="档案类别" @change="changeEditorPurpose">
                  <el-radio-button v-for="group in MODEL_PROFILE_GROUPS" :key="group.id" :value="group.id" :disabled="editorActiveChat && group.id !== 'chat'">{{ group.label }}</el-radio-button>
                </el-radio-group>
                <p v-if="editorActiveChat" class="hint">切换类别前请启用另一个对话默认档案。</p>
              </div>
              <label class="fl">{{ editor.purpose === 'ocr' ? '服务协议' : '服务商' }}</label>
              <el-select v-model="editor.provider" style="width: 100%" :aria-label="editor.purpose === 'ocr' ? '服务协议' : '服务商'" @change="changeEditorProvider">
                <el-option v-for="pre in editorProviders" :key="pre.provider" :label="pre.name" :value="pre.provider" />
              </el-select>
              <label class="fl" for="model-profile-address">Base URL</label>
              <el-input
                id="model-profile-address"
                v-model="editor.baseUrl"
                :placeholder="editor.purpose === 'ocr' ? '输入该协议对应的服务地址' : '输入 OpenAI 兼容基址，例如 http://host.docker.internal:11434/v1'"
                @input="resetDiscovery"
              >
                <template v-if="editor.purpose !== 'ocr'" #append>
                  <el-button :loading="discovery.loading" @click="discoverModels">获取模型</el-button>
                </template>
              </el-input>
              <label class="fl" for="model-profile-key">API Key</label>
              <el-input
                id="model-profile-key"
                v-model="editor.apiKey"
                :placeholder="editor.hasKey ? '已配置（' + editor.keyHint + '），留空使用原密钥' : '输入服务提供的密钥，需要时填写'"
                type="password"
                show-password
                @input="resetDiscovery"
              />
              <template v-if="editorMissingKey && editor.purpose !== 'ocr'">
                <span />
                <p class="model-msg bad">
                  云端服务通常需要 API Key。填写后点击「获取模型」验证，缺少密钥可能导致 401 错误。
                </p>
              </template>
              <label class="fl" for="model-profile-model">{{ editor.purpose === 'ocr' ? '模型标识' : '模型名' }}</label>
              <!-- 取到列表就用可搜索下拉（仍允许直接输入：有些服务不列自定义接入点），没取到就退回纯输入 -->
              <el-select
                v-if="discovery.ok && discovery.models.length"
                id="model-profile-model"
                v-model="editor.model"
                filterable
                allow-create
                default-first-option
                style="width: 100%"
                placeholder="选择模型，或直接输入模型名"
              >
                <el-option
                  v-for="m in discoveryModels"
                  :key="m.id"
                  :label="m.embedding ? m.id + '（嵌入模型）' : m.id"
                  :value="m.id"
                />
              </el-select>
              <el-input v-else id="model-profile-model" v-model="editor.model" :placeholder="editor.purpose === 'ocr' ? '填写 OCR 模型名称' : '填写模型名，或点击获取模型'" />
              <template v-if="discovery.message">
                <span />
                <p class="model-msg" :class="{ bad: !discovery.ok }">
                  {{ discovery.message }}
                  <span v-if="modelNotListed" class="model-warn">
                    · 当前模型名不在列表里（自定义接入点/微调模型常不出现在 /models，可忽略）
                  </span>
                </p>
              </template>
              <template v-if="discovery.hint">
                <span />
                <p class="model-hint">{{ discovery.hint }}</p>
              </template>
              <template v-if="editor.purpose === 'chat'">
                <span id="model-profile-capability" class="fl">输入能力</span>
                <div role="group" aria-labelledby="model-profile-capability" aria-describedby="model-profile-image-hint">
                  <el-checkbox
                    :model-value="editor.supportsImages === true"
                    @change="value => editor.supportsImages = value"
                  >支持图片输入</el-checkbox>
                  <p id="model-profile-image-hint" class="hint">{{ editor.supportsImages === null
                    ? '此档案尚未标记图片能力。确认所填服务支持图片后，勾选并保存。'
                    : '勾选并保存后，此档案可分配给需要图片输入的任务。' }}</p>
                  <template v-if="editor.supportsImages === true">
                    <el-checkbox
                      :model-value="editor.jsonPrefill === true"
                      aria-describedby="model-profile-json-prefill-hint"
                      @change="value => editor.jsonPrefill = value"
                    >JSON 续写兼容</el-checkbox>
                    <p id="model-profile-json-prefill-hint" class="hint">仅在模型服务支持助手消息续写时启用，供原文自动核对使用。</p>
                  </template>
                </div>
              </template>
              <label class="fl" for="model-profile-note">备注</label>
              <el-input id="model-profile-note" v-model="editor.note" placeholder="选填" />
            </div>
            <div class="ai-actions">
              <el-button v-if="editorOcrRoute" type="primary" :loading="savingProfile" :disabled="routingBusy" @click="saveProfile(true)">保存并选用</el-button>
              <el-button :type="editorOcrRoute ? 'default' : 'primary'" :loading="savingProfile && !editorOcrRoute" :disabled="savingProfile" @click="saveProfile()">{{ editorOcrRoute ? '仅保存' : '保存' }}</el-button>
              <el-button :disabled="savingProfile" @click="editor.open = false">取消</el-button>
              <span v-if="editor.purpose === 'ocr' && editorOcrProvider?.note" class="hint">{{ editorOcrProvider.note }}</span>
            </div>
          </section>

          <template v-if="modelGroup === 'chat'">
          <section class="sec">
            <h3 class="sec-title">生成参数</h3>
            <div class="field">
              <label class="lbl" for="parameter-profile">模型档案</label>
              <div class="inline">
                <el-select id="parameter-profile" v-model="paramProfile" style="width: 280px" @change="loadParamOf">
                  <el-option v-for="p in chatProfileOptions" :key="p.id" :label="p.name + '（' + p.model + '）'" :value="p.id" />
                </el-select>
                <el-button :loading="paramTesting" :disabled="!paramProfile" @click="testParamProfile">测试连接</el-button>
                <el-tag v-if="paramProfileActive" size="small" type="success" effect="plain">当前生效</el-tag>
                <el-button v-else :disabled="!paramProfile" @click="activateParamProfile">设为生效</el-button>
              </div>
              <p class="hint">{{ paramProfileHint }}</p>
            </div>
          <template v-if="paramProfile">
            <p class="hint net-hint">生成参数随档案保存。留空时使用默认值。</p>
            <div class="field">
              <label class="lbl">思考模式</label>
              <div class="inline">
                <el-radio-group :model-value="param.thinking" aria-label="思考模式" @change="(v) => saveParam('thinking', v)">
                  <el-radio-button value="">跟随默认</el-radio-button>
                  <el-radio-button value="enabled">开启</el-radio-button>
                  <el-radio-button value="disabled">关闭</el-radio-button>
                </el-radio-group>
                <el-select
                  :model-value="param.reasoningEffort"
                  class="effort-select"
                  aria-label="思考强度"
                  :disabled="!paramThinkingOn"
                  placeholder="思考强度"
                  @change="(v) => saveParam('reasoningEffort', v)"
                >
                  <el-option label="强度：服务端默认" value="" />
                  <el-option label="none · 几乎不思考，最省" value="none" />
                  <el-option label="minimal · 极简思考" value="minimal" />
                  <el-option label="low · 简单任务" value="low" />
                  <el-option label="medium · 中等" value="medium" />
                  <el-option label="high · 日常（推荐）" value="high" />
                  <el-option label="xhigh · 较高" value="xhigh" />
                  <el-option label="max · 复杂推理，最贵" value="max" />
                </el-select>
              </div>
              <p class="hint">
                「跟随默认」= 由模型决定：DeepSeek 的 flash / reasoner 与 V4 系列默认开启思考，deepseek-chat 默认不开。
                思考强度仅对 DeepSeek 官方端点（api.deepseek.com）生效。
                <b>润色 / 整理格式默认走快速通道（不思考）</b>，只有把思考模式显式设为「开启」才会让它们也思考。
              </p>
            </div>
            <div class="field-row">
              <div class="field grow">
                <label class="lbl" for="parameter-max-tokens">最大输出</label>
                <div class="inline">
                  <el-input
                    id="parameter-max-tokens"
                    :model-value="param.maxTokens"
                    placeholder="跟随默认（8192）"
                    style="width: 170px"
                    @change="(v) => saveParam('maxTokens', v)"
                  />
                  <span class="unit">tokens</span>
                </div>
              </div>
              <div class="field grow">
                <label class="lbl">
                  温度
                  <el-tag v-if="!paramTempAllowed" size="small" type="info" effect="plain">当前不生效</el-tag>
                </label>
                <div class="inline">
                  <el-slider
                    aria-label="温度"
                    :model-value="param.temperature === null ? 0.3 : Number(param.temperature)"
                    :min="0"
                    :max="2"
                    :step="0.1"
                    :disabled="!paramTempAllowed"
                    class="temp-slider"
                    @change="(v) => saveParam('temperature', v)"
                  />
                  <span class="unit">{{ param.temperature === null ? '跟随默认' : Number(param.temperature).toFixed(1) }}</span>
                </div>
                <p v-if="!paramTempAllowed" class="hint">
                  思考模式已开启：DeepSeek V4 等模型在思考时会忽略温度，请求里已不带该参数。
                </p>
              </div>
            </div>
          </template>
          </section>
          </template>
          <section class="sec">
            <h3 class="sec-title">模型分工</h3>
            <div v-for="row in groupRoutes" :key="row.task" class="route-row">
              <div class="route-main">
                <b class="route-label">{{ row.label }}</b>
                <span class="hint">{{ row.why }}</span>
                <span v-if="taskHints[row.task]" class="hint">{{ taskHints[row.task] }}</span>
                <span v-if="isEmbeddingTask(row)" class="hint">{{ row.configured ? ('当前嵌入模型：' + (row.effectiveModel || row.model)) : '未配置嵌入模型，关键词检索仍可用' }}{{ row.reason ? ' · ' + row.reason : '' }}</span>
                <span v-else-if="row.reason" class="hint">{{ row.reason }}</span>
              </div>
              <el-select
                :model-value="profileTargetsForTask(row, profiles).some(t => t.id === row.target) ? row.target : (routingPurpose(row) === 'ocr' ? 'disabled' : '')"
                :placeholder="row.targetLabel || '选择档案'"
                :aria-label="taskHints[row.task] ? `${row.label}。${taskHints[row.task]}` : row.label"
                :disabled="routingBusy || !profileTargetsForTask(row, profiles).length"
                @change="(v) => setTaskTarget(row, v)"
              >
                <el-option
                  v-for="t in profileTargetsForTask(row, profiles)"
                  :key="t.id"
                  :label="routingTargetLabel(t, row)"
                  :value="t.id"
                />
              </el-select>
            </div>
          </section>

        </div>

        <section v-if="pane === 'prompt'" class="prompt-pane" :aria-busy="loading">
          <div v-if="loading" class="prompt-placeholder" role="status">正在读取提示词…</div>
          <div v-else-if="!promptSource" class="prompt-placeholder" role="alert">
            <span>读取提示词失败。</span>
            <el-button size="small" @click="load">重新读取</el-button>
          </div>
          <template v-else>
            <div class="prompt-toolbar">
              <div class="prompt-editor-label">
                <label for="chat-prompt-editor">系统提示词</label>
                <el-tag size="small" type="info" effect="plain" :class="{ 'prompt-custom-source': promptSource === 'custom' }">
                  {{ promptSources[promptSource] }}
                </el-tag>
              </div>
              <div class="prompt-actions">
                <el-button size="small" :icon="Upload" :disabled="saving" @click="pickPromptFile('chatPrompt')">导入 .md</el-button>
                <el-button v-if="promptSource === 'custom'" size="small" :disabled="saving || !form.chatPrompt.trim()" @click="setPromptDraft('')">恢复默认</el-button>
              </div>
            </div>
            <el-input
              id="chat-prompt-editor"
              v-model="form.chatPrompt"
              class="prompt-editor"
              type="textarea"
              :readonly="saving"
              aria-describedby="chat-prompt-purpose"
              placeholder="留空时沿用部署配置或内置默认。"
            />
            <div class="prompt-meta">
              <span>{{ form.chatPrompt.length.toLocaleString() }} 字符</span>
              <el-button v-if="promptDirty" size="small" link type="primary" :disabled="saving" @click="setPromptDraft(baseline.chatPrompt)">撤销修改</el-button>
            </div>
            <div v-if="promptImport.chatPrompt" class="import-bar">
              <span class="import-file" :title="promptImport.chatPrompt.name">{{ promptImport.chatPrompt.name }}</span>
              <span class="hint">{{ promptImport.chatPrompt.label }} · {{ promptImport.chatPrompt.chars }} 字</span>
              <el-select
                :model-value="promptImport.chatPrompt.mode"
                class="import-mode"
                aria-label="提示词导入方式"
                :disabled="saving"
                @change="(m) => rePromptMode('chatPrompt', m)"
              >
                <el-option label="自动识别" value="auto" />
                <el-option label="仅取代码块" value="fence" />
                <el-option label="整体导入" value="whole" />
              </el-select>
              <el-button size="small" link type="primary" :disabled="saving" @click="undoPromptImport('chatPrompt')">撤销导入</el-button>
            </div>
          </template>
        </section>

        <div v-if="pane === 'cli'" class="cli-settings">
          <section>
            <h3 class="sec-title">连接当前实例</h3>
            <p>已安装 LearnHub CLI 时，在 PowerShell 或其他终端运行下方命令。<code>app list</code> 列出可用命令，<code>--base-url</code> 指定正在访问的实例。</p>
            <div class="cli-command">
              <code>{{ appCommand }}</code>
              <el-button size="small" :icon="CopyDocument" @click="copyAppCommand">复制命令</el-button>
            </div>
          </section>
          <section>
            <h3 class="sec-title">让智能体执行应用操作</h3>
            <p>在对话中描述要完成的操作。查询直接返回结果，写入操作会先生成确认卡片。</p>
          </section>
          <section>
            <div class="cli-source-heading">
              <h3 class="sec-title">源码工作副本</h3>
              <el-button size="small" :loading="sourceStatusLoading" @click="refreshSourceWorkspaceStatus">刷新状态</el-button>
            </div>
            <div class="cli-source-status">
              <div role="status" class="cli-source-state">
                <el-tag class="cli-source-state-tag" size="small"
                  :class="{ 'cli-source-online': !sourceStatusLoading && sourceWorkspaceStatus?.available }"
                  :type="!sourceStatusLoading && sourceWorkspaceStatus?.available ? 'primary' : 'info'"
                  effect="plain">{{ sourceStatusLabel }}</el-tag>
                <span v-if="sourceWorkspaceStatus?.available">
                  <strong>{{ sourceWorkspaceStatus.workspace }}</strong>
                  <span v-if="sourceWorkspaceStatus.head" class="cli-source-head">基准 <code>{{ sourceWorkspaceStatus.head }}</code></span>
                </span>
                <span v-else-if="sourceStatusError">{{ sourceStatusError }}</span>
                <span v-else-if="!sourceStatusLoading && sourceWorkspaceStatus?.configured">启动本机 CLI 的源码工作进程后，刷新连接状态。</span>
                <span v-else-if="!sourceStatusLoading">在部署配置启用源码连接后，可绑定本机的 Git 工作副本。</span>
              </div>
              <p v-if="sourceWorkspaceStatus?.available && sourceShells.length" class="cli-source-shells">
                可用终端 <span>{{ sourceShells.join(' · ') }}</span>
              </p>
            </div>
            <p>连接后，智能体可读取仓库中的文本源码并提出改动，涵盖前端、后端、CLI、测试和部署配置。你确认差异后，本机 CLI 将改动写入绑定的 Git 工作副本。</p>
            <p>可用终端用于查看该工作副本的 Git 状态、差异和版本。</p>
          </section>
        </div>

        <div v-show="pane === 'skill'">
          <section class="sec">
            <h3 class="sec-title">
              已安装技能
              <span class="sec-actions">
                <el-button type="primary" :icon="Upload" @click="pickSkillFile('')">上传技能</el-button>
                <el-link type="primary" :underline="false" class="skill-reload" :disabled="skillsLoading" @click="loadSkills">
                  重新读取
                </el-link>
              </span>
            </h3>
            <div v-if="skillsLoading" class="hint">读取中…</div>
            <div v-else-if="!skills.length" class="skill-empty">
              <p class="hint">没找到技能文件，可点「上传技能」新建（目录：<code>skills/&lt;技能名&gt;/SKILL.md</code>）</p>
            </div>
            <div v-else class="skill-list">
              <div v-for="s in skills" :key="s.id" class="skill-item">
                <div class="skill-row">
                  <span class="skill-name">{{ s.name }}</span>
                  <el-tag size="small" effect="plain">{{ skillUsage(s.appliesTo) }}</el-tag>
                  <span class="hint skill-meta">{{ s.chars }} 字</span>
                  <el-button size="small" text type="primary" @click="pickSkillFile(s.id)">替换</el-button>
                </div>
                <div class="skill-path" :title="s.description ? s.description + '\n' + s.path : s.path">{{ s.path }}</div>
              </div>
            </div>

            <!-- 上传（新建 / 替换）确认区：先选文件，再确认写入 -->
            <div v-if="skillImport" class="skill-import">
              <div class="skill-import-row">
                <span class="skill-import-file" :title="skillImport.name">{{ skillImport.name || '未选择文件' }}</span>
                <template v-if="skillImport.raw">
                  <span class="hint">{{ skillText(skillImport).length }} 字</span>
                  <el-select
                    :model-value="skillImport.mode"
                    aria-label="技能导入方式"
                    class="import-mode"
                    @change="reSkillMode"
                  >
                    <el-option label="整体导入" value="whole" />
                    <el-option label="自动识别" value="auto" />
                    <el-option label="仅取代码块" value="fence" />
                  </el-select>
                </template>
              </div>
              <div class="skill-import-row">
                <el-input
                  v-if="!skillImport.id"
                  v-model="skillImport.newId"
                  class="skill-newid"
                  aria-label="技能名"
                  placeholder="技能名（小写字母开头）"
                />
                <span v-else class="hint">将替换 <b>{{ skillImport.id }}</b></span>
                <el-button
                  type="primary"
                  :loading="skillSaving"
                  :disabled="!skillImport.raw"
                  @click="confirmSkillUpload"
                >
                  确认写入
                </el-button>
                <el-link type="info" :underline="false" class="skill-reload" @click="skillImport = null">取消</el-link>
              </div>
            </div>
          </section>
        </div>

        <div v-show="pane === 'category'">
      <!-- 分类管理 -->
        <div class="mgmt-head">
          <span class="hint">分类用于组织笔记 / 速查卡 / 资料，支持多级</span>
          <el-button type="primary" :icon="Plus" @click="addCategory(0)">新建顶级分类</el-button>
        </div>
        <el-table
          :data="categories"
          v-loading="catLoading"
          row-key="id"
          :tree-props="{ children: 'children' }"
          default-expand-all
          empty-text="还没有分类，点右上角新建一个吧"
          size="small"
        >
          <el-table-column prop="name" label="分类名称" min-width="160" />
          <el-table-column label="操作" width="240">
            <template #default="{ row }">
              <el-button link type="primary" :icon="Plus" size="small" @click="addCategory(row.id)">子分类</el-button>
              <el-button link type="primary" size="small" @click="renameCategory(row)">改名</el-button>
              <el-button link type="danger" size="small" @click="removeCategory(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        </div>

        <div v-show="pane === 'tag'">
      <!-- 标签管理 -->
        <div class="mgmt-head">
          <span class="hint">标签可跨分类给笔记打标，一篇笔记可挂多个标签</span>
          <el-button type="primary" :icon="Plus" @click="addTag">新建标签</el-button>
        </div>
        <el-table :data="tags" v-loading="tagLoading" size="small" empty-text="还没有标签">
          <el-table-column prop="name" label="标签名称" min-width="160">
            <template #default="{ row }">
              <el-tag effect="plain" type="info"># {{ row.name }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="useCount" label="使用次数" width="90">
            <template #default="{ row }">{{ row.useCount ?? 0 }}</template>
          </el-table-column>
          <el-table-column label="操作" width="180">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="renameTag(row)">改名</el-button>
              <el-button link type="danger" size="small" @click="removeTag(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        </div>


        <!-- 隐藏的文件选择器：提示词导入 / 技能上传（必须留在模板里，按钮通过 ref 触发）-->
          <!-- 隐藏的文件选择器：现在只服务「对话提示词」的导入（导入目标由 pickPromptFile 记录） -->
          <input
            ref="fileInputRef"
            type="file"
            accept=".md,.markdown,.txt,text/markdown,text/plain"
            class="import-hidden"
            @change="onPromptFile"
          />

          <!-- 隐藏的文件选择器：技能上传（新建 / 替换 SKILL.md，目标由 skillImport.id 决定） -->
          <input
            ref="skillFileRef"
            type="file"
            accept=".md,.markdown,.txt,text/markdown,text/plain"
            class="import-hidden"
            @change="onSkillFile"
          />
      </div>
    </div>

    <template #footer>
      <template v-if="pane === 'knowledge'">
        <span v-if="knowledgeState.dirty" class="knowledge-footer-hint">{{ knowledgeState.count }} 项待保存</span>
        <el-button v-if="knowledgeState.view === 'parameters'" text class="knowledge-reset" :disabled="knowledgeState.saving || knowledgeState.rebuilding || !knowledgeState.loaded" @click="knowledgePanel?.resetDefaults()">恢复知识库默认</el-button>
        <el-button @click="visible = false">关闭</el-button>
        <el-button v-if="knowledgeState.view === 'parameters' || knowledgeState.dirty" type="primary" :loading="knowledgeState.saving" :disabled="knowledgeState.rebuilding || !knowledgeState.loaded || !knowledgeState.dirty" @click="knowledgePanel?.save()">保存知识库设置</el-button>
      </template>
      <template v-else-if="pane === 'prompt'">
        <span v-if="promptSource" class="prompt-footer-status" role="status">{{ promptStatus }}</span>
        <el-button @click="visible = false">关闭</el-button>
        <el-button type="primary" :loading="saving" :disabled="!promptDirty || loading" @click="save">保存提示词</el-button>
      </template>
      <template v-else>
        <el-button v-if="pane === 'model'" text :disabled="loading || saving || !promptSource" @click="resetAll">恢复通用 AI 默认设置</el-button>
        <el-button @click="visible = false">关闭</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.settings-dialog.el-dialog) {
  --settings-gutter: clamp(20px, 2.5vw, 32px);
  --settings-page-size: clamp(20px, 2.2vw, var(--font-title));
  --settings-page-line: var(--lh-title);
  --settings-section-size: 16px;
  --settings-section-line: var(--lh-heading);
  --settings-body-size: var(--font-body);
  --settings-body-line: var(--lh-body);
  --settings-caption-size: var(--font-caption);
  --settings-caption-line: var(--lh-caption);
  --settings-control-height: var(--control-h);
  --settings-inline-control-height: var(--control-h-inline);
  --el-component-size: var(--settings-control-height);
  --el-font-size-base: var(--settings-body-size);
  height: min(780px, calc(100dvh - 48px));
  max-width: calc(100vw - 40px);
  margin: auto;
  padding: 0;
  overflow: hidden;
}
:global(.settings-dialog > .el-dialog__header) {
  margin: 0;
  padding: 14px 56px 14px 20px;
  border-bottom: 1px solid var(--app-border);
}
:global(.settings-dialog > .el-dialog__header .el-dialog__headerbtn) { top: 4px; right: 6px; }
:global(.settings-dialog > .el-dialog__body) {
  padding: 0;
  overflow: hidden;
  font-size: var(--settings-body-size);
  line-height: var(--settings-body-line);
}
:global(.settings-dialog > .el-dialog__footer) {
  padding: 12px var(--settings-gutter);
  border-top: 1px solid var(--app-border);
}
.settings-title {
  display: flex;
  align-items: center;
  gap: 10px;
  color: var(--app-text-1);
  font-size: 18px;
  font-weight: 650;
  line-height: var(--settings-section-line);
}
.settings-title .el-icon {
  width: 30px;
  height: 30px;
  border-radius: var(--radius-sm);
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
}
.knowledge-footer-hint { margin-right: auto; font-size: var(--settings-caption-size); color: var(--app-text-3); }
.knowledge-reset { margin-right: auto; color: var(--app-text-3); }
.knowledge-footer-hint + .knowledge-reset { margin-right: 0; }
:global(.settings-dialog .el-button:not(.el-button--small)) {
  font-size: var(--settings-body-size);
}
:global(.settings-dialog .el-button.el-button--small) {
  --el-button-size: var(--settings-inline-control-height);
  min-height: var(--settings-inline-control-height);
  font-size: var(--settings-caption-size);
}
:global(.settings-dialog .el-input__wrapper),
:global(.settings-dialog .el-select__wrapper),
:global(.settings-dialog .el-radio-button__inner) {
  box-sizing: border-box;
  min-height: var(--settings-control-height);
  font-size: var(--settings-body-size);
}
:global(.settings-dialog .el-radio-button__inner) {
  padding-block: 0;
  display: inline-flex;
  align-items: center;
}
:global(.settings-dialog .el-textarea__inner) {
  font-size: var(--settings-body-size);
  line-height: var(--settings-body-line);
}
.settings {
  display: flex;
  flex-direction: column;
  gap: 18px;
  min-height: 200px;
}

.sec-title {
  margin: 0 0 10px;
  font-size: var(--settings-section-size);
  line-height: var(--settings-section-line);
  font-weight: 650;
  color: var(--app-text-1);
  display: flex;
  align-items: center;
  gap: 8px;
}

.reset-link {
  font-size: var(--settings-caption-size);
  margin-left: auto;
}

.prompt-pane {
  display: grid;
  gap: 8px;
}
.prompt-toolbar, .prompt-meta, .prompt-placeholder {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.prompt-toolbar, .prompt-meta { justify-content: space-between; }
.prompt-editor-label, .prompt-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.prompt-editor-label label {
  color: var(--app-text-1);
  font-weight: 600;
}
.prompt-custom-source {
  --el-tag-text-color: var(--app-brand-deep);
  --el-tag-border-color: var(--app-brand-soft);
  --el-tag-bg-color: var(--app-brand-soft);
}
.prompt-actions .el-button { margin: 0; }
.prompt-editor :deep(.el-textarea__inner) {
  height: clamp(240px, 48dvh, 465px);
  padding: 12px 14px;
  line-height: 1.7;
  resize: vertical;
}
.prompt-meta {
  min-height: 24px;
  color: var(--app-text-2);
  font-size: var(--settings-caption-size);
  font-variant-numeric: tabular-nums;
}
.prompt-footer-status, .prompt-placeholder {
  color: var(--app-text-2);
  font-size: var(--settings-caption-size);
}
.prompt-footer-status {
  margin-inline-end: auto;
  text-align: start;
}
.cli-settings { display: grid; gap: var(--space-lg); }
.cli-settings p { margin: 0; color: var(--app-text-2); }
.cli-settings section + section { padding-top: var(--space-md); border-top: 1px solid var(--app-border-weak); }
.cli-command {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 10px;
  padding: 10px 12px;
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius-sm);
  background: var(--app-bg);
  color: var(--app-text-1);
}
.cli-command code { min-width: 0; overflow-wrap: anywhere; }
.cli-source-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px 12px;
  margin-bottom: 7px;
}
.cli-source-heading h3 { margin: 0; }
.cli-source-status {
  padding: 8px 11px;
  margin-bottom: 8px;
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius-sm);
  background: var(--app-bg);
  color: var(--app-text-2);
}
.cli-source-state {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 9px;
  align-items: baseline;
  overflow-wrap: anywhere;
}
.cli-source-state strong { color: var(--app-text-1); }
.cli-source-state-tag { --el-tag-text-color: var(--app-text-2); }
.cli-source-state-tag.cli-source-online { --el-tag-text-color: var(--app-brand-deep); }
.cli-source-head { margin-inline-start: 8px; }
.cli-settings .cli-source-shells { margin-top: 4px; }
.cli-source-shells span { margin-inline-start: 5px; color: var(--app-text-1); }
.cli-source-status ~ p + p { margin-top: 5px; }
.import-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 9px 12px;
  border: 1px solid var(--app-border-weak);
  border-radius: var(--radius-sm);
  background: var(--app-bg);
}

/* 文件名可能很长：限宽 + 省略号，完整名走 title 悬浮查看 */
.import-file {
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--settings-caption-size);
  color: var(--app-text-1);
  font-weight: 600;
}

.import-mode {
  width: 118px;
}

.import-hidden {
  display: none;
}

/* ---- 技能：列表 + 上传（新建 / 替换 SKILL.md） ---- */
.sec-actions {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: var(--space-sm);
}

/* ---- 设置面板排版：左侧分组菜单 + 右侧单组内容 ---- */
.settings-body {
  display: grid;
  grid-template-columns: 184px minmax(0, 1fr);
  grid-template-rows: minmax(0, 1fr);
  height: 100%;
  min-width: 0;
  min-height: 0;
}
.settings-nav {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  padding: 18px 12px;
  border-inline-end: 1px solid var(--app-border);
  background: var(--app-bg);
  overflow-y: auto;
  overscroll-behavior: contain;
}
.settings-nav-mobile { display: none; }
.nav-item {
  display: flex;
  align-items: center;
  gap: 11px;
  flex: none;
  border: 0;
  background: transparent;
  text-align: left;
  font: inherit;
  font-size: var(--settings-body-size);
  line-height: var(--settings-body-line);
  color: var(--app-text-2);
  min-height: 40px;
  padding: 7px 12px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition: background-color var(--dur-fast) ease, color var(--dur-fast) ease;
}
.nav-item .el-icon, .settings-nav-mobile .el-icon { flex: none; font-size: 17px; }
.nav-item:hover {
  background: var(--app-card);
  color: var(--app-text-1);
}
.nav-item.on {
  background: var(--app-brand-soft);
  color: var(--app-brand-deep);
  font-weight: 600;
}
.settings-pane {
  overflow-y: auto;
  padding: var(--space-lg) var(--settings-gutter);
  min-width: 0;
  min-height: 0;
  overscroll-behavior: contain;
}
.settings-pane > :not(.import-hidden) { max-width: 820px; margin-inline: auto; }
.nav-item:focus-visible, .settings-pane:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
@media (max-width: 760px) {
  :global(.settings-dialog.el-dialog) {
    --settings-gutter: 14px;
    height: calc(100dvh - 16px);
    max-width: calc(100vw - 16px);
    max-height: calc(100dvh - 16px);
  }
  :global(.settings-dialog > .el-dialog__header) { padding: 10px 52px 10px var(--settings-gutter); }
  :global(.settings-dialog > .el-dialog__footer) { padding-block: 10px; }
  :global(.settings-dialog > .el-dialog__header .el-dialog__headerbtn) { top: 0; right: 0; }
  .settings-body { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto minmax(0, 1fr); }
  .settings-nav { display: none; }
  .settings-nav-mobile {
    display: block;
    padding: 8px var(--settings-gutter);
    border-bottom: 1px solid var(--app-border-weak);
    background: var(--app-bg);
  }
  .settings-nav-mobile .el-select { width: 100%; }
  .settings-pane { padding-block: 14px 20px; }
  .knowledge-footer-hint { flex-basis: 100%; text-align: left; }
  .prompt-editor :deep(.el-textarea__inner) { height: clamp(208px, 42dvh, 375px); }
  .prompt-footer-status { flex: 1 0 100%; }
}
/* 分组内的 section 不再各占一大块：收紧间距与留白 */
.settings-pane .sec + .sec {
  margin-top: 20px;
  padding-top: 20px;
  border-top: 1px solid var(--app-border);
}
.settings-page-heading {
  margin-bottom: 20px;
}
.settings-page-title {
  margin: 0;
  color: var(--app-text-1);
  font-size: var(--settings-page-size);
  line-height: var(--settings-page-line);
}
.settings-page-heading p {
  margin: var(--space-xs) 0 0;
  color: var(--app-text-2);
  font-size: 13px;
  line-height: 1.6;
}
/* 每款缩略图保留自己的颜色，切换皮肤后仍可对比。 */
.appearance-pane { container-type: inline-size; }
.appearance-skins.el-radio-group {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  align-items: stretch;
}
.appearance-skin.el-radio {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  grid-template-rows: auto 1fr;
  align-items: start;
  gap: 9px 8px;
  height: auto;
  min-width: 0;
  margin: 0;
  padding: 9px;
  white-space: normal;
  background: var(--app-card);
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
}
.appearance-skin:hover { border-color: var(--app-brand); }
.appearance-skin.is-checked {
  border-color: var(--app-brand);
  background: color-mix(in srgb, var(--app-brand-soft) 28%, var(--app-card));
  box-shadow: 0 0 0 1px var(--app-brand);
}
.appearance-skin:has(:focus-visible) {
  outline: 2px solid var(--app-brand-deep);
  outline-offset: 2px;
}
.appearance-skin :deep(.el-radio__input) {
  grid-area: 2 / 1;
  margin-top: 4px;
}
.appearance-skin :deep(.el-radio__label) { display: contents; }
.skin-caption {
  display: grid;
  grid-area: 2 / 2;
  gap: 2px;
  min-width: 0;
  color: var(--app-text-2);
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
}
.skin-caption strong {
  color: var(--app-text-1);
  font-size: var(--settings-body-size);
}
.skin-preview {
  --sample-panel: #fff;
  --sample-side: #f3faf8;
  --sample-line: #d0dcda;
  --sample-accent: #047b6e;
  --sample-border: #d0dfdc;
  position: relative;
  grid-area: 1 / 1 / 2 / -1;
  display: grid;
  place-items: center;
  overflow: hidden;
  padding: 10px;
  border-radius: 6px;
  border: 1px solid var(--sample-border);
  background: #e9f4f1;
}
.skin-preview.preview-dark {
  --sample-panel: #182221;
  --sample-side: #131b1a;
  --sample-line: #465d58;
  --sample-accent: #2dd4bf;
  --sample-border: #324f48;
  background: #1d3330;
}
.skin-preview--classic {
  --sample-panel: #f7f8fa;
  --sample-side: #fff;
  --sample-line: #dce3e6;
  --sample-accent: #0e9f8e;
  --sample-border: #dce1e7;
  background: #edf0f3;
}
.skin-preview--classic.preview-dark {
  --sample-panel: #121b1a;
  --sample-side: #1a2624;
  background: #23302e;
}
.skin-preview--mono {
  --sample-side: #fafafa;
  --sample-line: #cacaca;
  --sample-accent: #171717;
  --sample-border: #d6d6d6;
  background: #f2f2f2;
}
.skin-preview--mono.preview-dark {
  --sample-panel: #151515;
  --sample-side: #0b0b0b;
  --sample-line: #4b4b4b;
  --sample-accent: #fafafa;
  --sample-border: #404040;
  background: #242424;
}
.skin-preview.skin-preview--firefly {
  --sample-panel: rgb(255 255 255 / 72%);
  --sample-side: rgb(255 255 255 / 84%);
  --sample-line: #bfddd0;
  --sample-accent: #167052;
  --sample-border: #bad9cd;
  --sample-wash: linear-gradient(90deg, rgb(248 250 248 / 42%), transparent 75%);
  background: var(--sample-wash), url('../assets/firefly-wallpaper.webp') right 20% / cover no-repeat #e0ece4;
}
.skin-preview--firefly.preview-dark {
  --sample-panel: rgb(23 40 35 / 75%);
  --sample-side: rgb(13 25 24 / 84%);
  --sample-line: #496b61;
  --sample-accent: #77e7b4;
  --sample-border: #365f54;
  --sample-wash: linear-gradient(90deg, rgb(13 25 24 / 64%), rgb(13 25 24 / 20%) 82%);
}
.skin-preview-window {
  position: relative;
  z-index: 1;
  display: grid;
  grid-template-columns: 28% minmax(0, 1fr);
  width: min(100%, 156px);
  height: 64px;
  overflow: hidden;
  border: 1px solid var(--sample-border);
  border-radius: 5px;
  background: var(--sample-panel);
  box-shadow: 0 2px 6px #0000000d;
}
.skin-preview-sidebar,
.skin-preview-paper {
  position: relative;
}
.skin-preview-sidebar { background: var(--sample-side); border-right: 1px solid var(--sample-border); }
.skin-preview-sidebar::before,
.skin-preview-paper::before {
  content: '';
  position: absolute;
  inset: 10px 20% auto;
  height: 3px;
  border-radius: 4px;
  background: var(--sample-accent);
  box-shadow: 0 12px var(--sample-line), 0 22px var(--sample-line), 0 32px var(--sample-line), 0 42px var(--sample-line);
}
.skin-preview-paper::before {
  inset: 10px 47% auto 12%;
  height: 5px;
  box-shadow: none;
}
.skin-preview-paper::after {
  content: '';
  position: absolute;
  inset: 24px 12% auto;
  height: 4px;
  border-radius: 4px;
  background: var(--sample-line);
  box-shadow: 0 11px var(--sample-line), 0 22px var(--sample-line);
}
.skin-preview--classic .skin-preview-paper::before {
  inset: 9px 10% auto;
  height: 13px;
  border-radius: 2px;
  background: repeating-linear-gradient(90deg, var(--sample-accent) 0 21%, transparent 21% 26%);
}
.skin-preview--classic .skin-preview-paper::after {
  top: 32px;
  box-shadow: 0 10px var(--sample-line);
}
.skin-preview--mono .skin-preview-window {
  grid-template-columns: 1fr;
  grid-template-rows: 14px 1fr;
  border-radius: 1px;
  box-shadow: none;
}
.skin-preview--mono .skin-preview-sidebar {
  border: 0;
  border-bottom: 1px solid var(--sample-border);
}
.skin-preview--mono .skin-preview-sidebar::before {
  inset: 5px 8% auto;
  border-radius: 1px;
  background: repeating-linear-gradient(90deg, var(--sample-line) 0 15%, transparent 15% 21%);
  box-shadow: none;
}
.skin-preview--mono .skin-preview-sidebar::after {
  content: '';
  position: absolute;
  inset: 5px auto auto 8%;
  width: 13%;
  height: 3px;
  background: var(--sample-accent);
}
.skin-preview--mono .skin-preview-paper::before {
  inset: 9px 8% auto;
  border-radius: 0;
  height: 7px;
  background: repeating-linear-gradient(90deg, var(--sample-accent) 0 12%, transparent 12% 27.5%);
}
.skin-preview--mono .skin-preview-paper::after {
  inset: 23px 8% auto;
  height: 1px;
  box-shadow: 0 8px var(--sample-line), 0 16px var(--sample-line);
}
.skin-preview--firefly .skin-preview-window {
  justify-self: start;
  width: min(70%, 140px);
}
.skin-preview-pet {
  position: absolute;
  z-index: 2;
  right: 4px;
  bottom: 2px;
  width: 50px;
  height: 50px;
  background: url('../assets/firefly-pet.webp') center / contain no-repeat;
}
.appearance-modes :deep(.el-radio-button__inner) {
  justify-content: center;
  gap: 6px;
  min-width: 100px;
}
.appearance-modes .el-icon { font-size: 16px; }
.settings-pane :deep(.el-radio-button:has(:focus-visible) .el-radio-button__inner) {
  outline: 2px solid var(--app-brand-deep);
  outline-offset: 2px;
  z-index: 1;
}
.appearance-toggle { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.appearance-toggle .sec-title { margin-bottom: var(--space-xs); }
.appearance-toggle .sec-title label { cursor: pointer; }
.appearance-toggle .el-switch { flex: none; }
@container (max-width: 688px) {
  .appearance-skins.el-radio-group { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
  .appearance-skin.el-radio { padding: var(--space-sm); }
  .skin-preview { padding: var(--space-sm); }
}
@container (max-width: 332px) {
  .skin-caption > span { display: none; }
}
@media (max-width: 520px) {
  .appearance-modes { display: flex; width: 100%; }
  .appearance-modes :deep(.el-radio-button) { flex: 1 1 auto; }
  .appearance-modes :deep(.el-radio-button__inner) { width: 100%; min-width: 0; padding-inline: 6px; font-size: 13px; }
  .settings-pane .sec + .sec { margin-top: var(--space-md); padding-top: var(--space-md); }
}
/* 模型档案列表 */
.model-groups {
  margin-bottom: 16px;
}
.profile-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius-sm);
  margin-block: 10px;
}
.profile-row.profile-active {
  border-color: color-mix(in srgb, var(--app-brand) 30%, var(--app-card));
  background: color-mix(in srgb, var(--app-brand-soft) 26%, var(--app-card));
}
.profile-main {
  display: flex;
  align-items: center;
  gap: 4px 8px;
  min-width: 0;
  flex: 1 1 220px;
  overflow-wrap: anywhere;
  flex-wrap: wrap;
}
.profile-name {
  font-size: var(--settings-body-size);
  color: var(--app-text-1);
}
.profile-meta {
  flex-basis: 100%;
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
}
.profile-acts .el-button + .el-button, .inline .el-button + .el-button, .ai-actions .el-button + .el-button { margin-left: 0; }
.profile-acts {
  display: flex;
  gap: 6px;
  flex-shrink: 0;
  flex-wrap: wrap;
  max-width: 100%;
}
/* 预设「＋服务商」按钮 */
.preset-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 12px;
}
.preset-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-xs);
  border: 1px solid var(--app-border);
  background: transparent;
  color: var(--app-text-2);
  font-family: inherit;
  font-size: var(--settings-caption-size);
  min-height: var(--settings-inline-control-height);
  padding: var(--space-xs) var(--space-sm);
  border-radius: 8px;
  cursor: pointer;
  transition: background-color var(--dur-fast) ease, border-color var(--dur-fast) ease;
}
.preset-chip svg { width: 14px; height: 14px; }
.preset-chip:hover {
  color: var(--app-brand-deep);
  border-color: color-mix(in srgb, var(--app-brand) 45%, transparent);
  background: var(--app-brand-soft);
}
.preset-migrate {
  border-color: transparent;
}
/* 档案编辑表单 */
.profile-editor {
  padding: var(--space-md);
  border-radius: var(--radius-lg);
  background: var(--app-bg);
}
.settings-pane .sec + .profile-editor { border: 1px solid var(--app-border); }
.profile-editor :deep(#model-profile-name) { scroll-margin-top: 80px; }
.form-grid {
  display: grid;
  grid-template-columns: 84px minmax(0, 1fr);
  align-items: center;
  gap: 12px var(--space-md);
}
.form-grid .fl {
  font-size: var(--settings-body-size);
  line-height: var(--settings-body-line);
  color: var(--app-text-2);
  text-align: right;
}
/* 徽章：原来模板里用了 .badge/.badge-ok 但**全局与本文件都没有样式** —— 那个「当前生效」
   其实是纯文字，看着不像状态标记。这里补齐，并加上「缺密钥」这一档。 */
.badge {
  display: inline-block;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
  white-space: nowrap;
}
.badge-ok {
  background: var(--app-brand-soft);
  color: var(--app-brand-deep);
}
.badge-warn {
  background: rgba(180, 83, 9, 0.14);
  color: #b45309;
}
html.dark .badge-warn {
  background: rgba(240, 180, 41, 0.18);
  color: #f0b429;
}
/* 「获取模型」的结果与提示：占满整行、跟输入框左边对齐（第 1 列是 label，所以空一个 span） */
.model-msg {
  grid-column: 2 / -1;
  margin: -4px 0 0;
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
  color: var(--app-text-2);
}
.model-msg.bad {
  color: #c0392b;
}
html.dark .model-msg.bad {
  color: #ff8a80;
}
.model-warn {
  color: #b45309;
}
html.dark .model-warn {
  color: #f0b429;
}
.model-hint {
  grid-column: 2 / -1;
  margin: -4px 0 0;
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
  color: var(--app-text-3);
}
/* 模型分工表 */
.route-row {
  /* 用 grid 而不是 flex：右侧下拉的宽度必须由**容器**决定，不能被左侧文字长度牵着走。
     原来 flex + 下拉 224px 时，指示文字最长的那行（实体/概念页编译，460px）
     会把下拉**挤窄**成 200px —— 右边界还贴齐，所以看起来像"往右缩进了一下"（实测数据：
     多数行 selLeft=897/宽224，那一行 selLeft=921/宽200）。grid 之后列宽恒定。 */
  display: grid;
  grid-template-columns: minmax(0, 1fr) 240px;
  align-items: center;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--app-border-weak);
}
/* 下拉填满它那一列（宽度由上面的列宽统一决定） */
.route-row :deep(.el-select) {
  width: 100%;
}
.route-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.route-label {
  font-size: var(--settings-body-size);
  line-height: var(--settings-body-line);
  color: var(--app-text-1);
}
.net-hint {
  margin: 8px 0 0;
  line-height: var(--settings-caption-line);
}
.net-hint b {
  color: var(--app-text-1);
}

.skill-reload {
  font-size: var(--settings-caption-size);
}

.skill-empty {
  padding: 10px 12px;
  border: 1px dashed var(--app-border);
  border-radius: var(--radius-sm);
  background: var(--app-bg);
}

.skill-empty .hint {
  margin: 0;
}

.skill-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
}

.skill-item {
  padding: 10px 12px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius-sm);
  background: var(--app-bg);
}

.skill-row {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  flex-wrap: wrap;
}

.skill-name {
  overflow-wrap: anywhere;
  font-size: var(--settings-body-size);
  font-weight: 600;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  color: var(--app-text-1);
}

.skill-meta {
  margin-left: auto;
}

/* 路径可能很长（Windows 盘符 + 多级目录）：限宽省略，完整路径走 title */
.skill-path {
  margin-top: 6px;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: var(--settings-caption-size);
  color: var(--app-text-3);
}

.skill-import {
  margin-top: var(--space-sm);
  padding: 10px 12px;
  border: 1px solid var(--app-brand);
  border-radius: var(--radius-sm);
}

.skill-import-row {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  flex-wrap: wrap;
}

.skill-import-row + .skill-import-row {
  margin-top: var(--space-sm);
}

/* 文件名可能很长：限宽 + 省略号，完整名走 title */
.skill-import-file {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--settings-caption-size);
  font-weight: 600;
  color: var(--app-text-1);
}

.skill-newid {
  width: 200px;
}

.skill-empty code,
.hint code {
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--app-code-bg);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: var(--settings-caption-size);
  color: var(--app-text-1);
}

.preset-select {
  width: 150px;
  margin-left: auto;
  flex: none;
}

/* ---- API 接入表单 ---- */
.ai-form {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  min-width: 0;
}

.field-row {
  display: flex;
  gap: 18px;
  flex-wrap: wrap;
}

.field.grow {
  flex: 1 1 180px;
}
.field + .field-row, .hint + .field { margin-top: var(--space-md); }

.lbl {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: var(--settings-body-size);
  line-height: var(--settings-body-line);
  color: var(--app-text-2);
}

.lbl .reset-link {
  margin-left: auto;
}

.inline {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  min-width: 0;
}

.unit {
  font-size: var(--settings-caption-size);
  color: var(--app-text-3);
  white-space: nowrap;
}

.temp-slider {
  flex: 1 1 auto;
  margin: 0 4px;
}

.effort-select {
  width: 190px;
  flex: none;
}

/* ---- 已下线模型告警 ---- */
.warn-line {
  margin-top: 6px;
}

.warn-line :deep(.el-alert) {
  padding: 6px 10px;
  align-items: center;
}

.warn-line :deep(.el-alert__title) {
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
}

.warn-text {
  color: inherit;
}

.warn-fix {
  margin-left: 8px;
  font-size: var(--settings-caption-size);
  vertical-align: baseline;
}

.ai-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}

.ai-actions .hint {
  flex: 1 1 220px;
}

.hint {
  margin: 0;
  font-size: var(--settings-caption-size);
  line-height: var(--settings-caption-line);
  color: var(--app-text-2);
}

.mgmt-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

:deep(.el-textarea__inner),
:deep(.el-select__wrapper) {
  font-family: inherit;
}

.settings-pane :deep(.el-select),
.settings-pane :deep(.el-input),
.settings-pane :deep(.el-input-number) { max-width: 100%; }
.sec-title, .sec-actions { flex-wrap: wrap; min-width: 0; }

@media (max-width: 600px) {
  .model-groups, .form-grid :deep(.el-radio-group), .field :deep(.el-radio-group) {
    width: 100%;
    flex-wrap: nowrap;
  }
  .settings-pane :deep(.el-radio-button) { flex: 1 1 auto; }
  .settings-pane :deep(.el-radio-button__inner) { width: 100%; padding-inline: 6px; justify-content: center; font-size: 13px; }
  .profile-editor { padding: 10px; }
  .form-grid { grid-template-columns: minmax(0, 1fr); gap: var(--space-xs); }
  .form-grid .fl { margin-top: var(--space-xs); text-align: left; }
  .form-grid > span:empty { display: none; }
  .model-msg, .model-hint { grid-column: 1; margin: 0; }
  .route-row { grid-template-columns: minmax(0, 1fr); gap: 6px; }
  .profile-main { flex-basis: 100%; }
  .skill-newid { max-width: 100%; }
  .knowledge-footer-hint { flex-basis: 100%; }
}

</style>
