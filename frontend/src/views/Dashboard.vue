<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Clock, DataAnalysis, Document, ArrowRight } from '@element-plus/icons-vue'
import { newNoteDraftQuery } from '../composables/useNoteTabs.js'
import { skin } from '../composables/useTheme'
import { statsApi } from '../api'
import ActivityHeatmap from '../components/ActivityHeatmap.vue'
import StateView from '../components/StateView.vue'

const router = useRouter()
const classic = computed(() => skin.value === 'classic')
// 初始即置为 loading，避免首帧先闪一下「空状态」再被数据顶掉
const loading = ref(true)
const stats = ref({
  noteTotal: 0,
  refTotal: 0,
  categoryTotal: 0,
  tagTotal: 0,
  categoryStats: [],
  recentNotes: [],
})
const activityYear = ref(new Date().getFullYear())
const activityYears = Array.from({ length: 5 }, (_, index) => activityYear.value - index)
const activityLoading = ref(false)
const activityError = ref(false)
const activity = ref({ year: activityYear.value, total: 0, activeDays: 0, max: 0, days: [] })
let activityRequestId = 0

/** 总览数据加载失败原因。以前失败没有分支，卡片会显示 0 —— 那是假话，不是"暂无数据" */
const statsError = ref('')
/** 统计卡、最近笔记、分类分布共用同一个请求，失败时要一起收敛 */
const statsFailed = computed(() => Boolean(statsError.value) && !loading.value)

const cards = [
  { key: 'noteTotal', label: '笔记', icon: 'M7 3.5h7a3 3 0 0 1 3 3V20.5H7a3 3 0 0 1-3-3v-11a3 3 0 0 1 3-3Z M10 8h4M10 11.5h4M10 15h2' },
  { key: 'refTotal', label: '速查卡', icon: 'M13 2.5 5 10.5V21.5h14V2.5h-6Zm0 0v7h6M8.5 14h7M8.5 17h5' },
  { key: 'categoryTotal', label: '分类', icon: 'M3.5 7.5h7v13h-7zM13.5 3.5h7v17h-7zM3.5 3.5h4M20.5 3.5h0M6 11v1.5M16.5 11v1.5M16.5 7v1' },
  { key: 'tagTotal', label: '标签', icon: 'M11 3.5 20.5 13 13 20.5 3.5 11V3.5H11Zm-3.5 3.2a1 1 0 1 0 0-2 1 1 0 0 0 0 2Z' },
]

async function load() {
  loading.value = true
  statsError.value = ''
  try {
    stats.value = await statsApi.dashboard()
  } catch (e) {
    statsError.value = e?.message || '请求失败'
  } finally {
    loading.value = false
  }
}

async function loadActivity(year = activityYear.value) {
  const requestId = ++activityRequestId
  activityLoading.value = true
  activityError.value = false
  activity.value = { year, total: 0, activeDays: 0, max: 0, days: [] }
  try {
    const result = await statsApi.activity(year)
    if (requestId === activityRequestId) activity.value = result
  } catch {
    if (requestId === activityRequestId) activityError.value = true
  } finally {
    if (requestId === activityRequestId) activityLoading.value = false
  }
}

function changeActivityYear(year) {
  activityYear.value = year
  loadActivity(year)
}

function refreshActivity() {
  now.value = new Date()
  loadActivity()
}

/** 统计卡跳转目标：笔记/分类/标签都落到笔记列表页（可在那里继续筛选），速查卡去速查卡页 */
const STAT_TARGET = { noteTotal: '/notes', refTotal: '/refs', categoryTotal: '/notes', tagTotal: '/notes' }
function openStat(key) {
  router.push(STAT_TARGET[key])
}

const now = ref(new Date())
const dateLabel = computed(() => {
  const day = now.value
  const date = `${day.getMonth() + 1} 月 ${day.getDate()} 日`
  const week = '日一二三四五六'[day.getDay()]
  if (!classic.value) return `${day.getFullYear()} 年 ${date} · 星期${week}`
  const h = day.getHours()
  const greet = h < 6 ? '夜深了' : h < 12 ? '早上好' : h < 18 ? '下午好' : '晚上好'
  return `${greet}。${date} · 周${week}，今天也积累一点点。`
})

const distribution = computed(() => {
  const entries = stats.value.categoryStats.map(item => ({
    ...item, count: Number(item.noteCount || 0) + Number(item.refCount || 0),
  })).sort((a, b) => b.count - a.count)
  const max = entries[0]?.count || 1
  return entries.map(item => ({ ...item, width: item.count / max * 100 + '%' }))
})

function noteTime(value) {
  if (!value) return ''
  if (classic.value) return value.replace('T', ' ').slice(0, 16)
  const [date, time] = value.replace('T', ' ').split(' ')
  const today = now.value
  const year = String(today.getFullYear())
  const isoDay = [year, String(today.getMonth() + 1).padStart(2, '0'), String(today.getDate()).padStart(2, '0')].join('-')
  if (date === isoDay && time) return '今天 ' + time.slice(0, 5)
  return (date.startsWith(year + '-') ? date.slice(5) : date).replaceAll('-', '/')
}

function createNote() {
  router.push({ path: '/notes/new', query: newNoteDraftQuery() })
}

onMounted(() => {
  load()
  loadActivity()
  window.addEventListener('lh-learning-activity-changed', refreshActivity)
  window.addEventListener('focus', refreshActivity)
})

onBeforeUnmount(() => {
  activityRequestId += 1
  window.removeEventListener('lh-learning-activity-changed', refreshActivity)
  window.removeEventListener('focus', refreshActivity)
})
</script>

<template>
  <div class="page dashboard" v-loading="loading" aria-label="总览">
    <header class="overview-head">
      <h1 class="page-h2">总览</h1>
      <span class="date">{{ dateLabel }}</span>
    </header>

    <div v-if="!statsFailed" class="stat-grid">
      <button v-for="c in cards" :key="c.key" class="stat-card" type="button"
        :aria-label="`查看${c.label}，共 ${stats[c.key]}`" @click="openStat(c.key)">
        <span v-if="classic" class="stat-icon" aria-hidden="true">
          <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
            <path :d="c.icon" />
          </svg>
        </span>
        <span class="stat-label">{{ c.label }}</span>
        <strong class="stat-num">{{ stats[c.key] }}</strong>
      </button>
    </div>

    <StateView
      v-if="statsFailed"
      state="error"
      title="总览数据加载失败"
      :detail="statsError"
      action-label="重试"
      @action="load"
    />

    <div v-if="!statsFailed" class="lower">
      <section class="lower-card recent">
        <div class="card-head">
          <h2><Clock aria-hidden="true" />最近更新的笔记</h2>
          <button type="button" class="more" @click="router.push('/notes')">查看全部<ArrowRight aria-hidden="true" /></button>
        </div>
        <div v-if="stats.recentNotes.length" class="recent-list">
          <div v-if="classic" class="recent-columns">
            <span>标题</span><span class="category">分类</span><span>更新时间</span>
          </div>
          <button v-for="row in stats.recentNotes" :key="row.id" type="button" class="recent-note"
            @click="router.push(`/notes/${row.id}`)">
            <Document aria-hidden="true" />
            <span class="note-title" :title="row.title">{{ row.title || '未命名笔记' }}</span>
            <span class="category" :title="row.categoryName">{{ row.categoryName }}</span>
            <time :datetime="row.updatedAt" :title="(row.updatedAt || '').replace('T', ' ').slice(0, 16)">{{ noteTime(row.updatedAt) }}</time>
          </button>
        </div>
        <StateView v-else-if="!loading" state="empty" title="还没有笔记" action-label="新建笔记" @action="createNote" />
      </section>
      <section class="lower-card dist">
        <div class="card-head">
          <h2><DataAnalysis aria-hidden="true" />分类分布</h2>
          <span class="count-hint">笔记和速查卡</span>
        </div>
        <div v-if="distribution.length" class="category-list">
          <div v-for="s in distribution" :key="s.id" class="cat-row" :title="`${s.name} · ${s.noteCount} 篇笔记，${s.refCount} 张速查卡`">
            <span class="cat-name">{{ s.name }}</span>
            <div class="cat-bar-wrap"><div class="cat-bar" :style="{ width: s.width }"></div></div>
            <span class="cat-count">{{ s.count }}</span>
          </div>
        </div>
        <StateView v-else-if="!loading" state="empty" title="暂无分类" />
      </section>
    </div>

    <ActivityHeatmap
      :activity="activity"
      :year="activityYear"
      :years="activityYears"
      :loading="activityLoading"
      :error="activityError"
      @year-change="changeActivityYear"
      @retry="loadActivity()"
    />
  </div>
</template>

<style scoped>
.dashboard {
  max-width: 1536px;
  margin-inline: auto;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 18px;
  font-variant-numeric: tabular-nums;
}
.stat-grid, .lower-card {
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
  background: var(--firefly-surface, var(--app-card));
  box-shadow: var(--shadow-sm);
}
.overview-head, .card-head, .card-head h2, .more { display: flex; align-items: center; }
.overview-head { justify-content: space-between; gap: 8px; }
.date { font-size: 13px; color: var(--app-text-3); }
button {
  appearance: none;
  padding: 0;
  background: none;
  border: 0;
  border-radius: var(--radius);
  font: inherit;
  color: inherit;
  cursor: pointer;
  text-align: left;
  transition: background var(--dur-fast), color var(--dur-fast);
}
.stat-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  padding: 6px;
}
.stat-card {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding-block: 10px;
}
.stat-card + .stat-card::before {
  content: '';
  position: absolute;
  inset: 24% auto 24% 0;
  border-left: 1px solid var(--app-border);
}
.stat-label { color: var(--app-text-2); font-size: 14px; }
.stat-num { font-size: 24px; font-weight: 650; line-height: 1.3; overflow-wrap: anywhere; }
.card-head h2 svg, .recent-note svg { color: var(--app-brand); }
.stat-card:hover, .recent-note:hover, .more:hover { background: var(--app-brand-soft); color: var(--app-brand-deep); }
.lower { display: grid; grid-template-columns: minmax(0, 1.65fr) minmax(0, 1fr); gap: inherit; }
.lower-card { padding: 18px 22px 12px; min-width: 0; }
.card-head { min-height: 28px; justify-content: space-between; gap: 8px; margin-bottom: 8px; }
.card-head h2 { margin: 0; gap: 9px; font-weight: 650; font-size: 16px; }
.card-head h2 svg { width: 19px; height: 19px; }
.more { gap: 4px; padding: 5px 6px; margin-right: -6px; font-size: 13px; color: var(--app-brand); }
.more svg { width: 13px; height: 13px; }
.recent-list { margin-inline: -8px; }
.recent-note {
  width: 100%;
  display: grid;
  grid-template-columns: 18px minmax(0, 1fr) minmax(68px, 19%) 84px;
  align-items: center;
  gap: 10px;
  padding: 0 8px;
  min-height: 43px;
}
.recent-note + .recent-note { position: relative; }
.recent-note + .recent-note::before {
  content: '';
  position: absolute;
  inset: 0 8px auto;
  border-top: 1px solid var(--app-border-weak);
}
.recent-note svg { width: 17px; height: 17px; }
.note-title, .category, .cat-name { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.category, time, .count-hint { font-size: 12px; color: var(--app-text-3); }
time, .cat-count { text-align: right; }
.category-list { max-height: 258px; overflow: auto; scrollbar-width: thin; }
.cat-row { display: grid; align-items: center; gap: 14px; grid-template-columns: minmax(0, 28%) 1fr minmax(26px, auto); min-height: 42px; font-size: 13px; }
.cat-name { color: var(--app-text-2); }
.cat-bar-wrap { background: var(--app-code-bg); border-radius: 4px; }
.cat-bar { height: 7px; border-radius: inherit; background: color-mix(in srgb, var(--app-brand) 87%, var(--app-card)); }
.cat-count { font-weight: 600; }
@media (max-width: 1120px) {
  .lower { grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr); }
  .recent-note { grid-template-columns: 18px minmax(0, 1fr) 82px; }
  .category { display: none; }
}
@media (max-width: 860px) {
  .lower { grid-template-columns: minmax(0, 1fr); }
}
@media (max-width: 680px) {
  .dashboard { gap: 12px; }
  .date, .stat-label { font-size: 12px; }
  .stat-card { flex-direction: column; gap: 2px; padding-block: 5px; }
  .stat-num { font-size: 20px; max-width: 100%; }
  .lower-card { padding: 14px 16px 10px; }
  .recent-note { gap: 6px; grid-template-columns: 16px minmax(0, 1fr) 72px; }
  .card-head h2 { font-size: 15px; gap: 6px; }
}
</style>
