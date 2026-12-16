<script setup>
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ChatDotRound, Collection, Cpu, Document, Expand, FolderOpened, Fold, House, Monitor, Moon, Notebook, Setting, Sunny } from '@element-plus/icons-vue'
import { isDark, skin, toggleTheme } from '../composables/useTheme'
import { focusMode } from '../composables/useViewMode'
import AgentPanel from '../components/AgentPanel.vue'
import { useAgentOverlayHost } from '../composables/useAgentOverlayHost.js'
import { agentWorkspaceActive, agentWorkspaceHost } from '../composables/useAgentWorkspace.js'
import { backendDown, backendDownReason, backendMonitor } from '../utils/connectionState.js'

/**
 * 设置面板改成异步组件。
 * <p>注意不能只写 defineAsyncComponent —— 它的加载时机是「组件被实例化」，
 * 所以下面还必须用 v-if 控制它**第一次被打开后才挂载**，否则等于没省。
 * 挂载后不再卸载（settingsOpen 关闭只是隐藏），避免重复下载与丢状态。
 */
const SettingsDialog = defineAsyncComponent(() => import('../components/SettingsDialog.vue'))
const NoteWorkspace = defineAsyncComponent(() => import('../components/NoteWorkspace.vue'))

const route = useRoute()
const settingsOpen = ref(false)
const settingsMounted = ref(false)
const settingsPane = ref('')
const agentOverlayHost = useAgentOverlayHost()
const agentToolbarHost = ref(null)

/** 全局降级横幅的重试按钮状态 */
const probing = ref(false)
/**
 * 用户手动关掉了横幅。
 * <p>关闭只在「本次故障内」有效：backendDown 一变化（恢复、或又一次新的失败）就重置，
 * 否则用户会永远看不到后续的降级提示，那比不显示更危险。
 */
const bannerDismissed = ref(false)
watch(backendDown, () => {
  bannerDismissed.value = false
})

async function retryBackend() {
  probing.value = true
  try {
    await backendMonitor.check()
  } finally {
    probing.value = false
  }
}

/** 首次点「设置」时才把面板拉进来 */
function openSettings(pane = '') {
  settingsPane.value = pane
  settingsMounted.value = true
  settingsOpen.value = true
}

/**
 * 当前高亮哪个导航项。
 *
 * 原来是一串 if 判断（/notes、/refs、/files、/knowledge…），**漏掉的分支会静默回落到「总览」**——
 * 新增「智能体」页时就踩到了：进入 /agent 后左边高亮的是 01 总览（看起来像"点智能体跳到了总览"）。
 * 现在改成对 navItems 做**最长前缀匹配**：新增页面只要在 navItems 里登记过就自动正确，
 * 不会再因为忘加一个 if 而高亮错项。
 */
const activeMenu = computed(() => {
  const path = route.path
  let best = '/'
  for (const n of navItems) {
    if (n.index === '/') {
      continue // 首页单独兜底，不参与前缀匹配（否则任何路径都会被它"包含"）
    }
    if (path === n.index || path.startsWith(n.index + '/')) {
      if (n.index.length > best.length) {
        best = n.index
      }
    }
  }
  return best
})

/** 侧栏导航项：与 Element Plus 控件共用图标风格。 */
const navItems = [
  { index: '/', name: '总览', icon: House, group: '工作空间' },
  { index: '/notes', name: '笔记', icon: Notebook },
  { index: '/files', name: '资料库', icon: FolderOpened },
  { index: '/refs', name: '速查卡', icon: Document },
  { index: '/code', name: '代码库', icon: Monitor },
  { index: '/knowledge', name: '知识库', icon: Collection, group: '知识与 AI' },
  { index: '/agent', name: '智能体', icon: ChatDotRound },
  { index: '/knowledge-model', name: '本地知识模型', icon: Cpu },
]
const classicOrder = ['/', '/notes', '/refs', '/files', '/knowledge', '/knowledge-model', '/agent', '/code']
const classic = computed(() => skin.value === 'classic')
const menuItems = computed(() => classic.value
  ? [...navItems].sort((a, b) => classicOrder.indexOf(a.index) - classicOrder.indexOf(b.index))
  : navItems)

/** 侧栏折叠：收起后只剩图标（64px 图标栏），状态持久化到 localStorage */
const collapsed = ref(localStorage.getItem('lh-sidebar-collapsed') === '1')
const narrowViewport = window.matchMedia('(max-width: 1024px)')
const phoneViewport = window.matchMedia('(max-width: 680px)')
const narrowScreen = ref(narrowViewport.matches)
const phoneScreen = ref(phoneViewport.matches)
const sidebarCollapsed = computed(() => collapsed.value || narrowScreen.value)
const topNavigation = computed(() => skin.value === 'mono' && !narrowScreen.value && !focusMode.value)
const syncNarrowScreen = event => { narrowScreen.value = event.matches }
const syncPhoneScreen = event => { phoneScreen.value = event.matches }
onMounted(() => {
  backendMonitor.start()
  narrowViewport.addEventListener('change', syncNarrowScreen)
  phoneViewport.addEventListener('change', syncPhoneScreen)
})
onBeforeUnmount(() => {
  backendMonitor.stop()
  narrowViewport.removeEventListener('change', syncNarrowScreen)
  phoneViewport.removeEventListener('change', syncPhoneScreen)
})
function toggleCollapse() {
  collapsed.value = !collapsed.value
  localStorage.setItem('lh-sidebar-collapsed', collapsed.value ? '1' : '0')
}
</script>

<template>
  <div class="layout">
    <aside v-if="!phoneScreen && skin !== 'mono'" class="side" :class="{ collapsed: sidebarCollapsed }" v-show="!focusMode">
      <div class="logo">
        <!-- 品牌图：展开时用「图标 + 字标」组合标，折叠时只留图标。
             深色模式换一份"把文字提亮"的变体（图标本体两张一样），
             这样位图商标在两种主题下都不会变成一块白底。 -->
        <img
          v-if="!sidebarCollapsed"
          class="logo-lockup"
          :src="isDark ? '/brand-logo-dark.png' : '/brand-logo.png'"
          alt="学习工作台"
          draggable="false"
        />
        <img v-else class="logo-mark" src="/brand-icon.png" alt="学习工作台" draggable="false" />
        <button v-if="!narrowScreen && !classic" class="theme-btn collapse-btn" type="button" :title="sidebarCollapsed ? '展开侧栏' : '收起侧栏'" :aria-label="sidebarCollapsed ? '展开侧栏' : '收起侧栏'" :aria-expanded="!sidebarCollapsed" @click="toggleCollapse">
          <Expand v-if="sidebarCollapsed" class="foot-icon" aria-hidden="true" />
          <Fold v-else class="foot-icon" aria-hidden="true" />
        </button>
      </div>

      <nav class="workspace-nav" aria-label="主导航">
        <div v-if="classic && !sidebarCollapsed" class="nav-caption">WORKSPACE</div>
        <template v-for="n in menuItems" :key="n.index">
          <div v-if="n.group && !classic" class="nav-caption"><span>{{ n.group }}</span></div>
          <router-link
            :to="n.index"
            class="tn-item"
            :class="{ on: activeMenu === n.index }"
            :title="sidebarCollapsed ? n.name : undefined"
            :aria-label="n.name"
            :aria-current="activeMenu === n.index ? 'page' : undefined"
          >
            <span class="tn-ico" aria-hidden="true"><component :is="n.icon" /></span>
            <span class="tn-name">{{ n.name }}</span>
          </router-link>
        </template>
      </nav>

      <div v-if="skin === 'firefly' && !sidebarCollapsed" class="firefly-signature" aria-label="流萤主题">
        <div class="firefly-signature-copy">
          <span class="firefly-signature-en" aria-hidden="true">FIREFLY</span>
          <strong>流萤</strong>
          <span class="firefly-signature-note">循着微光，继续前行</span>
        </div>
      </div>

      <div class="side-foot">
        <button v-if="classic && !narrowScreen" class="theme-btn" type="button" :title="sidebarCollapsed ? '展开侧栏' : '收起侧栏'" :aria-label="sidebarCollapsed ? '展开侧栏' : '收起侧栏'" :aria-expanded="!sidebarCollapsed" @click="toggleCollapse">
          <Expand v-if="sidebarCollapsed" class="foot-icon" aria-hidden="true" />
          <Fold v-else class="foot-icon" aria-hidden="true" />
          <span v-show="!sidebarCollapsed">收起侧栏</span>
        </button>
        <button class="theme-btn" type="button" title="设置" aria-label="设置" @click="openSettings()">
          <Setting class="foot-icon" aria-hidden="true" />
          <span v-show="!sidebarCollapsed">设置</span>
        </button>
        <button class="theme-btn" type="button" :title="isDark ? '切换到浅色模式' : '切换到深色模式'" :aria-label="isDark ? '浅色模式' : '深色模式'" @click="toggleTheme">
          <Sunny v-if="isDark" class="foot-icon" aria-hidden="true" />
          <Moon v-else class="foot-icon" aria-hidden="true" />
          <span v-show="!sidebarCollapsed">{{ isDark ? '浅色模式' : '深色模式' }}</span>
        </button>
        <div v-if="classic && !sidebarCollapsed" class="foot-note">Keep learning, keep growing</div>
      </div>
    </aside>

    <main class="content">
      <!-- 全局降级横幅：整条链路不可达时统一说明，避免各页面的空态被误读成"我的数据没了"。
           页面级失败态说"这一块没加载出来"，这条说"后端没连上"，两者分工不同。 -->
      <div v-if="backendDown && !bannerDismissed" class="offline-bar" role="alert">
        <span class="ob-dot" aria-hidden="true" />
        <span class="ob-text">
          <b>后端服务未连接</b>
          <span class="ob-why">{{ backendDownReason }}；页面上的内容可能不是最新的</span>
        </span>
        <button class="ob-btn" type="button" :disabled="probing" @click="retryBackend">
          {{ probing ? '正在重试…' : '重试连接' }}
        </button>
        <button class="ob-close" type="button" aria-label="关闭提示" @click="bannerDismissed = true">×</button>
      </div>
      <NoteWorkspace :top-navigation="topNavigation">
        <template #navigation="locations">
          <div v-if="topNavigation" class="console-heading">
            <router-link to="/" class="console-brand" aria-label="LearnHub 总览">LearnHub</router-link>
            <nav class="console-nav" aria-label="主导航">
              <router-link v-for="n in navItems" :key="n.index"
                :to="n.index === '/notes' ? locations.notes : n.index === '/files' ? locations.files : n.index"
                :aria-current="activeMenu === n.index ? 'page' : undefined">
                <component :is="n.icon" aria-hidden="true" />{{ n.name }}
              </router-link>
            </nav>
          </div>
          <el-dropdown v-else-if="phoneScreen || focusMode || skin === 'mono'" trigger="click" placement="bottom-start" max-height="78dvh">
            <button type="button" class="nav-trigger" title="主导航" aria-label="主导航">
              <Expand aria-hidden="true" />
            </button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-for="n in menuItems" :key="n.index" :icon="n.icon"
                  :divided="!classic && !!n.group && n.index !== '/'" :aria-current="activeMenu === n.index ? 'page' : undefined"
                  @click="$router.push(n.index)">{{ n.name }}</el-dropdown-item>
                <el-dropdown-item divided :icon="Setting" @click="openSettings()">设置</el-dropdown-item>
                <el-dropdown-item :icon="isDark ? Sunny : Moon" @click="toggleTheme">{{ isDark ? '浅色模式' : '深色模式' }}</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </template>
        <template #actions>
          <div ref="agentToolbarHost" class="toolbar-launcher" />
          <template v-if="topNavigation">
            <button type="button" class="nav-trigger" :title="isDark ? '浅色模式' : '深色模式'" :aria-label="isDark ? '浅色模式' : '深色模式'" @click="toggleTheme">
              <Sunny v-if="isDark" aria-hidden="true" />
              <Moon v-else aria-hidden="true" />
            </button>
            <button type="button" class="nav-trigger" title="设置" aria-label="设置" @click="openSettings()">
              <Setting aria-hidden="true" />
            </button>
          </template>
        </template>
        <router-view />
      </NoteWorkspace>
    </main>

    <AgentPanel :overlay-host="agentOverlayHost" :toolbar-host="agentToolbarHost"
      :workspace-host="agentWorkspaceActive ? agentWorkspaceHost : null" @open-model-settings="openSettings('model')" />

    <!-- 设置面板：首次打开后才挂载（懒加载，不进首屏包） -->
    <SettingsDialog v-if="settingsMounted" v-model="settingsOpen" :initial-pane="settingsPane" />
  </div>
</template>

<style scoped>
.layout {
  display: flex;
  height: 100%;
  height: 100dvh;
  min-width: 0;
  min-height: 0;
}

.side {
  width: 216px;
  flex-shrink: 0;
  min-height: 0;
  max-height: 100dvh;
  overflow-y: auto;
  background: var(--app-side);
  border-right: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  transition: background-color var(--dur) ease, border-color var(--dur) ease, width var(--dur) var(--ease);
}

.logo {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 76px;
  padding: 16px 14px 12px 18px;
  gap: 8px;
}

.logo-lockup {
  height: 42px;
  min-width: 0;
  max-width: 100%;
  width: auto;
  object-fit: contain;
  display: block;
  user-select: none;
  -webkit-user-drag: none;
}

.logo-mark {
  width: 36px;
  height: 36px;
  display: block;
  border-radius: var(--radius-lg);
  user-select: none;
  -webkit-user-drag: none;
}

.nav-caption {
  padding: 24px 14px 6px;
  color: var(--app-text-3);
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.05em;
}
.nav-caption:first-child { padding-top: 10px; }

.workspace-nav {
  flex: 1;
  min-height: 0;
  padding: 0 12px 24px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  overflow-y: auto;
  overflow-x: hidden;
}

.tn-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 12px;
  min-height: 42px;
  padding: 0 13px;
  border: 1px solid transparent;
  border-radius: var(--radius);
  color: var(--app-text-2);
  font-size: var(--font-body);
  font-weight: 500;
  text-decoration: none;
  transition: color var(--dur-fast) ease, background-color var(--dur-fast) ease, border-color var(--dur-fast) ease;
}

.tn-ico {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  flex-shrink: 0;
}

.tn-ico :deep(svg) {
  width: 19px;
  height: 19px;
}

.tn-name {
  white-space: nowrap;
}

.tn-item:hover {
  color: var(--app-text-1);
  background: var(--app-bg);
}

.tn-item.on {
  color: var(--app-brand-deep);
  font-weight: 600;
  background: var(--app-brand-soft);
}

.tn-item.on::after {
  content: '';
  width: 4px;
  height: 16px;
  margin-left: auto;
  border-radius: 4px;
  background: var(--app-brand);
}

.tn-item:focus-visible,
.theme-btn:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: -2px;
}

.firefly-signature {
  position: relative;
  flex-shrink: 0;
  height: 140px;
  margin: 0 16px 16px;
  overflow: hidden;
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
  background-color: var(--app-side);
  background-image:
    linear-gradient(90deg, var(--app-side), color-mix(in srgb, var(--app-side) 84%, transparent) 28%, transparent 70%),
    linear-gradient(0deg, color-mix(in srgb, var(--app-side) 90%, transparent), transparent 58%),
    url('../assets/firefly-wallpaper.webp');
  background-position: center, center, right -8px top -10px;
  background-size: cover, cover, 340px auto;
  background-repeat: no-repeat;
}

.firefly-signature::before {
  content: '';
  position: absolute;
  top: 10px;
  left: 10px;
  width: 54px;
  height: 40px;
  background: url('../assets/firefly-flight.svg') center / contain no-repeat;
  opacity: .65;
  pointer-events: none;
}

.firefly-signature-copy {
  position: absolute;
  inset: auto 12px 12px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
}

.firefly-signature-en {
  color: var(--app-brand-deep);
  font-size: 9px;
  font-weight: 650;
  letter-spacing: .2em;
}

.firefly-signature-copy strong {
  color: var(--app-text-1);
  font-size: var(--font-heading);
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: .14em;
}

.firefly-signature-note {
  color: var(--app-text-2);
  font-size: 10px;
  line-height: var(--lh-caption);
}

/* 装饰不挤占短屏导航的可用高度。 */
@media (max-height: 790px) {
  .firefly-signature { display: none; }
}

@media (forced-colors: active) {
  .firefly-signature { background-image: none; }
  .firefly-signature::before { display: none; }
}

.side-foot {
  flex-shrink: 0;
  margin: 0 16px;
  padding: 14px 0 18px;
  border-top: 1px solid var(--app-border-weak);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.theme-btn {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 12px;
  min-height: 40px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: var(--radius);
  background: transparent;
  color: var(--app-text-2);
  font-size: 14px;
  font-family: inherit;
  cursor: pointer;
  transition: color var(--dur-fast) ease, background-color var(--dur-fast) ease;
}

.nav-trigger svg, .foot-icon {
  width: 18px;
  height: 18px;
  flex-shrink: 0;
}

.theme-btn:hover {
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
}

.theme-btn.collapse-btn, .nav-trigger {
  width: 32px;
  min-height: 32px;
  flex: none;
  display: grid;
  place-items: center;
  padding: 0;
  color: var(--app-text-2);
  border: 0;
  border-radius: var(--radius);
  background: transparent;
  cursor: pointer;
}
.nav-trigger:hover, .theme-btn.collapse-btn:hover { background: var(--app-bg); color: var(--app-brand); }
.toolbar-launcher { display: contents; }

/* 保留经典侧栏的收起入口、分组标题和当前项圆点。 */
html[data-skin="classic"] .side:not(.collapsed) { width: 224px; }
html[data-skin="classic"] .side:not(.collapsed) .logo {
  min-height: 92px;
  padding: 24px 24px 20px;
}
html[data-skin="classic"] .logo-lockup { height: 38px; }
html[data-skin="classic"] .nav-caption {
  padding: 12px 14px 5px;
  color: var(--app-text-2);
  font-size: 10px;
  letter-spacing: .15em;
}
html[data-skin="classic"] .workspace-nav { gap: 5px; }
html[data-skin="classic"] .tn-item {
  min-height: 44px;
  font-size: 13.5px;
  border-radius: var(--radius-lg);
}
html[data-skin="classic"] .tn-item.on { border-color: color-mix(in srgb, var(--app-brand) 12%, transparent); }
html[data-skin="classic"] .tn-item.on::after { width: 5px; height: 5px; }
html[data-skin="classic"] .side-foot .theme-btn { min-height: 36px; font-size: 12px; }
html[data-skin="classic"] .foot-icon { width: 16px; height: 16px; }
.foot-note { margin-top: 14px; padding-left: 10px; font-size: 10px; color: var(--app-text-2); }
@media (max-height: 600px) {
  .foot-note { display: none; }
  html[data-skin="classic"] .side:not(.collapsed) .logo { min-height: 56px; padding-block: 10px; }
}

/* 黑白控制台在宽屏使用一行横向主导航，为文档和图谱让出侧栏宽度。 */
.console-heading { display: flex; align-items: center; gap: clamp(16px, 2.4vw, 42px); }
.console-brand {
  font: 800 22px/1.1 'Segoe UI', system-ui, sans-serif;
  letter-spacing: -.05em;
  text-decoration: none;
  color: var(--app-text-1);
}
.console-nav {
  display: flex;
  align-items: center;
  padding: 4px;
  gap: 3px;
  background: var(--app-code-bg);
  border-radius: 14px;
  border: 1px solid var(--app-border);
}
.console-nav a {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 0 clamp(9px, .9vw, 16px);
  height: 34px;
  color: var(--app-text-3);
  white-space: nowrap;
  text-decoration: none;
  border-radius: 10px;
  font-weight: 500;
  transition: color var(--dur-fast), background var(--dur-fast);
}
.console-nav a:hover { color: var(--app-text-1); }
.console-nav a[aria-current] {
  background: var(--app-card);
  box-shadow: var(--shadow-md);
  font-weight: 650;
  color: var(--app-text-1);
}
.console-nav svg { height: 16px; width: 16px; }
@media (max-width: 1220px) {
  .console-nav svg { display: none; }
  .console-nav a { padding: 0 10px; font-size: 13px; }
}

.content {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
  overflow: hidden;
  background: var(--app-bg);
  transition: background-color var(--dur) ease;
}

/* 全局降级横幅：整宽状态条，贴在内容区顶部（滚动时保持可见）。
   用 Element Plus 的 warning 系列，深浅色主题下都由 EP 自己换色。 */
.offline-bar {
  flex: none;
  position: sticky;
  top: 0;
  z-index: 5;
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  padding: 8px 20px;
  border-bottom: 1px solid var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
  color: var(--app-text-1);
  font-size: var(--font-caption);
}

.ob-dot {
  flex-shrink: 0;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--el-color-warning);
}

.ob-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
  min-width: 0;
}

.ob-why {
  color: var(--app-text-2);
  overflow-wrap: anywhere;
}

.ob-btn {
  flex-shrink: 0;
  padding: 4px 12px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius);
  background: var(--app-card);
  color: var(--app-text-1);
  font: inherit;
  cursor: pointer;
  transition: border-color var(--dur) var(--ease), color var(--dur) var(--ease);
}

.ob-btn:hover:not(:disabled) {
  border-color: var(--app-brand);
  color: var(--app-brand);
}

.ob-btn:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: 2px;
}

.ob-btn:disabled {
  cursor: progress;
  opacity: .6;
}

.ob-close {
  flex-shrink: 0;
  width: 24px;
  height: 24px;
  padding: 0;
  border: 0;
  border-radius: var(--radius);
  background: transparent;
  color: var(--app-text-2);
  font-family: inherit;
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.ob-close:hover {
  background: var(--el-color-warning-light-7);
  color: var(--app-text-1);
}

.ob-close:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: 2px;
}

/* 窄屏：横幅内容换行，重试按钮独占一行，避免挤成一条看不清的细条 */
@media (max-width: 680px) {
  .offline-bar {
    flex-wrap: wrap;
    padding: 8px 12px;
  }

  .ob-btn {
    width: 100%;
  }
}

/* 窄屏继续使用 64px 图标栏，导航和底部操作均保持可点击。 */
.side.collapsed {
  width: 64px;
}

.side.collapsed .logo {
  flex-direction: column;
  min-height: auto;
  padding: 16px 8px;
  justify-content: center;
}
.side.collapsed .nav-caption:first-child,
.side.collapsed .nav-caption span { display: none; }
.side.collapsed .nav-caption { margin: 6px 8px; border-top: 1px solid var(--app-border); padding: 0; }

.side.collapsed .workspace-nav {
  padding: 0 8px 16px;
  gap: 6px;
}

.side.collapsed .tn-name {
  display: none;
}

.side.collapsed .tn-item {
  justify-content: center;
  min-height: 44px;
  padding: 0;
  gap: 0;
}

.side.collapsed .tn-item.on::after {
  display: none;
}

.side.collapsed .side-foot {
  margin: 0 8px;
  padding: 12px 0 16px;
  gap: 4px;
}

.side.collapsed .theme-btn {
  justify-content: center;
  min-height: 40px;
  padding: 0;
}

@media (max-height: 600px) {
  .logo, .side.collapsed .logo { min-height: 56px; padding-block: 10px; }
  .nav-caption { padding-block: 4px; }
  .workspace-nav, .side.collapsed .workspace-nav { padding-bottom: 8px; gap: 2px; }
  .side-foot, .side.collapsed .side-foot { padding-block: 6px; }
}
</style>
