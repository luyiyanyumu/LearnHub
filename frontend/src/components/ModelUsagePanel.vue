<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { modelApi } from '../api'
import { useUsagePages } from './useUsagePages.js'

const ranges = [7, 30, 90]
const days = ref(ranges[0])
const snapshot = ref(null)
const report = computed(() => snapshot.value?.days === days.value ? snapshot.value : null)
const loading = ref(false)
const error = ref('')
const views = { summary: '按操作汇总', daily: '按天统计', instances: '单次操作' }
const view = ref('summary')
const viewSwitch = ref(null)
const selectedDate = ref('')
const selectedGroup = ref(null)
const expandedId = ref(null)
const instances = useUsagePages(modelApi.usageOperations)
const calls = useUsagePages(modelApi.usageCalls)
const daysNewestFirst = computed(() => [...(report.value?.daily || [])].reverse())
const rows = computed(() => view.value === 'instances' ? instances.page.rows
  : view.value === 'daily' ? daysNewestFirst.value : report.value?.rows || [])
const tokens = [
  { field: 'promptTokens', reported: 'promptReportedCalls', label: '输入 Token' },
  { field: 'completionTokens', reported: 'completionReportedCalls', label: '输出 Token' },
  { field: 'totalTokens', reported: 'reportedCalls', label: '总 Token' },
]
const number = new Intl.NumberFormat('zh-CN')
const yuan = new Intl.NumberFormat('zh-CN', {
  style: 'currency', currency: 'CNY', minimumFractionDigits: 2, maximumFractionDigits: 8,
})
const beijing = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
function clockTime(iso) {
  if (!iso) return '—'
  const value = new Date(iso)
  return Number.isFinite(value.getTime()) ? beijing.format(value) : '—'
}
const groupKey = row => JSON.stringify([row.operation, row.model, row.profile ?? ''])
const groupLabel = row => [row.operation, row.model, row.profile && row.profile !== row.model ? row.profile : ''].filter(Boolean).join(' · ')
const filtered = computed(() => !!selectedDate.value || !!selectedGroup.value)

function selectGroup(key) {
  selectedGroup.value = report.value?.rows.find(row => groupKey(row) === key) ?? null
}
function focusViewSwitch() {
  return nextTick(() => viewSwitch.value?.$el.querySelector('input:checked')?.focus())
}
function clearFilters(refocus = false) {
  selectedDate.value = ''
  selectedGroup.value = null
  if (refocus) return focusViewSwitch()
}
function drillDown(row) {
  const daily = view.value === 'daily'
  selectedDate.value = daily ? row.date : ''
  selectedGroup.value = daily ? null : row
  view.value = 'instances'
  return focusViewSwitch()
}
function toggleInstance(id) {
  expandedId.value = expandedId.value === id ? null : id
  calls.reset(expandedId.value ? { operationId: expandedId.value } : null)
}
function collapseInstance() {
  expandedId.value = null
  calls.reset()
}
function loadInstances() {
  collapseInstance()
  const group = selectedGroup.value
  return instances.reset(view.value === 'instances' ? {
    days: days.value,
    ...(selectedDate.value && { date: selectedDate.value }),
    ...(group && { operation: group.operation, model: group.model, profile: group.profile ?? '' }),
  } : null)
}
function changeInstancePage(action) {
  collapseInstance()
  return instances[action]()
}

let activeRequest
async function refreshSummary() {
  activeRequest?.abort()
  const request = new AbortController()
  activeRequest = request
  loading.value = true
  error.value = ''
  try {
    const result = await modelApi.usage(days.value, request.signal)
    if (activeRequest === request) snapshot.value = result
  } catch (failure) {
    if (activeRequest === request) error.value = failure?.message || '模型用量暂时无法读取'
  } finally {
    if (activeRequest === request) {
      activeRequest = null
      loading.value = false
    }
  }
}

function refresh() {
  if (view.value === 'instances') loadInstances()
  return refreshSummary()
}
watch(days, () => { clearFilters(); refreshSummary() }, { immediate: true })
watch([view, days, selectedDate, selectedGroup], loadInstances)
onBeforeUnmount(() => {
  activeRequest?.abort()
  activeRequest = null
  instances.reset()
  calls.reset()
})

const unreported = usage => usage.calls - usage.reportedCalls
const tokenCount = (tokens, reportedCalls) => reportedCalls > 0 && Number.isFinite(tokens) ? number.format(tokens) : '—'
const price = usage => usage.pricedCalls > 0 && Number.isFinite(usage.costCny) ? yuan.format(usage.costCny) : '—'
const callPrice = call => Number.isFinite(call.costCny) ? yuan.format(call.costCny) : '—'
</script>

<template>
  <section class="model-usage" aria-label="模型用量统计">
    <div class="usage-controls">
      <el-radio-group v-model="days" size="small" aria-label="统计时段">
        <el-radio-button v-for="range in ranges" :key="range" :value="range">近 {{ range }} 天</el-radio-button>
      </el-radio-group>
      <el-button size="small" :loading="loading" @click="refresh">刷新</el-button>
    </div>

    <div class="usage-results" :aria-busy="loading">
      <el-alert v-if="error" title="用量读取失败" :description="error" type="error" show-icon :closable="false" />
      <p v-if="loading && !report" class="usage-status" role="status">正在读取模型用量…</p>

      <template v-if="report">
        <p class="usage-period">{{ report.startDate }} 至 {{ report.endDate }}（北京时间）</p>
        <dl class="usage-overview">
          <div><dt>总 Token</dt><dd>{{ tokenCount(report.overview.totalTokens, report.overview.reportedCalls) }}</dd></div>
          <div class="usage-cny-total"><dt>DeepSeek 预估费用</dt><dd>{{ price(report.overview) }}</dd><small v-if="report.overview.unpricedDeepSeekCalls > 0" class="usage-missing">{{ number.format(report.overview.unpricedDeepSeekCalls) }} 次缺少计费数据</small></div>
          <div><dt>模型调用</dt><dd>{{ number.format(report.overview.calls) }} <small>次</small></dd></div>
          <div><dt>总量未上报</dt><dd>{{ number.format(unreported(report.overview)) }} <small>次</small></dd></div>
        </dl>

        <el-radio-group ref="viewSwitch" v-model="view" size="small" aria-label="用量视图" class="usage-views">
          <el-radio-button v-for="(label, key) in views" :key="key" :value="key">{{ label }}</el-radio-button>
        </el-radio-group>
        <template v-if="view === 'instances'">
          <div class="usage-filters">
            <el-select v-model="selectedDate" size="small" clearable aria-label="筛选日期" placeholder="全部日期">
              <el-option v-for="day in daysNewestFirst" :key="day.date" :label="day.date" :value="day.date" />
            </el-select>
            <el-select :model-value="selectedGroup ? groupKey(selectedGroup) : ''" size="small" clearable filterable
              aria-label="筛选操作、模型与档案" placeholder="全部操作与模型" @update:model-value="selectGroup">
              <el-option v-for="group in report.rows" :key="groupKey(group)" :label="groupLabel(group)" :value="groupKey(group)" />
            </el-select>
            <el-button v-if="filtered" size="small" @click="clearFilters(true)">清除筛选</el-button>
          </div>
          <p class="usage-note">每行是一次操作的完整用量，展开可看每笔调用。较早的调用只保留了汇总。</p>
          <p v-if="filtered" class="usage-note">只要有一笔调用符合筛选，就列出整次操作，包含跨日期、跨模型的调用。</p>
          <div v-if="instances.page.error" class="usage-failure" role="alert">
            {{ instances.page.error }} <el-button size="small" @click="instances.retry">重试</el-button>
          </div>
          <p v-if="instances.page.loading" class="usage-note" role="status">正在读取操作记录…</p>
        </template>
        <p v-if="view === 'daily' && !report.daily" class="usage-status" role="status">当前服务尚未提供按天统计。</p>
        <p v-else-if="!rows.length && (view !== 'instances' || instances.page.ready && !instances.page.loading && !instances.page.error)"
          class="usage-status" role="status">{{ view === 'instances' ? '所选范围内没有可展开的操作记录。' : '所选时段还没有模型调用记录。' }}</p>
        <table v-if="rows.length" class="usage-table" role="table"
          :aria-label="view === 'summary' ? '各操作的模型用量' : view === 'daily' ? '每日模型用量' : '单次操作的完整用量'">
          <thead role="rowgroup">
            <tr role="row">
              <th scope="col" role="columnheader">{{ view === 'summary' ? '操作与模型' : view === 'daily' ? '日期' : '操作与时间' }}</th>
              <th scope="col" role="columnheader">调用次数</th>
              <th v-for="token in tokens" :key="token.field" scope="col" role="columnheader">{{ token.label }}</th>
              <th scope="col" role="columnheader">{{ view === 'instances' ? '整次预估费用' : '预估费用' }}</th>
            </tr>
          </thead>
          <tbody role="rowgroup">
            <template v-for="row in rows" :key="row.operationId || row.date || groupKey(row)">
            <tr role="row">
              <th class="usage-operation" scope="row" role="rowheader">
                <template v-if="view === 'instances'">
                  <span>{{ row.operationLabel }}</span>
                  <time class="usage-model" :datetime="row.startedAt">{{ row.calls === 1 ? '调用时间' : '首次调用' }} {{ clockTime(row.startedAt) }}</time>
                  <time v-if="row.calls > 1" class="usage-model" :datetime="row.endedAt">最近调用 {{ clockTime(row.endedAt) }}</time>
                  <button type="button" class="usage-link" :aria-expanded="expandedId === row.operationId"
                    :aria-controls="expandedId === row.operationId ? 'usage-calls-' + row.operationId : undefined"
                    :aria-label="(expandedId === row.operationId ? '收起调用明细' : '查看调用明细') + '，' + row.operationLabel + '，' + clockTime(row.startedAt)"
                    @click="toggleInstance(row.operationId)">{{ expandedId === row.operationId ? '收起调用明细' : '查看调用明细' }}</button>
                </template>
                <template v-else>
                  <button type="button" class="usage-link" :aria-label="'查看单次操作，' + (view === 'daily' ? row.date : groupLabel(row))"
                    @click="drillDown(row)">{{ view === 'daily' ? row.date : row.operation }}</button>
                  <span v-if="view === 'summary'" class="usage-model">{{ row.model }}</span>
                  <span v-if="view === 'summary' && row.profile && row.profile !== row.model" class="usage-profile">{{ row.profile }}</span>
                </template>
              </th>
              <td role="cell">
                <span class="usage-cell-label" aria-hidden="true">调用次数</span>
                {{ number.format(row.calls) }}
                <small v-if="unreported(row)" class="usage-missing">{{ number.format(unreported(row)) }} 次未报总量</small>
              </td>
              <td v-for="token in tokens" :key="token.field" role="cell">
                <span class="usage-cell-label" aria-hidden="true">{{ token.label }}</span>
                {{ tokenCount(row[token.field], row[token.reported] ?? row.reportedCalls) }}
              </td>
              <td class="usage-price" role="cell">
                <span class="usage-cell-label" aria-hidden="true">{{ view === 'instances' ? '整次预估费用' : '预估费用' }}</span><strong>{{ price(row) }}</strong>
                <small v-if="row.unpricedDeepSeekCalls > 0" class="usage-missing">{{ number.format(row.unpricedDeepSeekCalls) }} 次缺少计费数据</small>
              </td>
            </tr>
            <tr v-if="view === 'instances' && expandedId === row.operationId" class="usage-expanded" role="row">
              <td role="cell" colspan="6">
                <section :id="'usage-calls-' + row.operationId" class="usage-details" :aria-label="row.operationLabel + '的调用明细'">
                  <h3>调用明细</h3>
                  <p v-if="calls.page.loading" class="usage-note" role="status">正在读取单次调用…</p>
                  <div v-if="calls.page.error" class="usage-failure" role="alert">
                    {{ calls.page.error }} <el-button size="small" @click="calls.retry">重试</el-button>
                  </div>
                  <p v-if="calls.page.ready && !calls.page.rows.length && !calls.page.error" class="usage-note" role="status">这次操作没有可显示的单次调用记录。</p>
                  <ol v-if="calls.page.rows.length" class="usage-calls" aria-label="按时间倒序的模型调用">
                    <li v-for="call in calls.page.rows" :key="call.id">
                      <div class="usage-call-heading"><strong>{{ call.operation }}</strong><time :datetime="call.occurredAt">{{ clockTime(call.occurredAt) }}</time></div>
                      <div class="usage-model">{{ call.model }}<template v-if="call.profile && call.profile !== call.model"> · {{ call.profile }}</template></div>
                      <dl class="usage-call-values">
                        <div v-for="token in tokens" :key="token.field"><dt>{{ token.label }}</dt><dd>{{ tokenCount(call[token.field], 1) }}</dd></div>
                        <div><dt>单笔预估费用</dt><dd>{{ callPrice(call) }}<small v-if="call.unpricedDeepSeek" class="usage-missing">缺少计费数据</small></dd></div>
                      </dl>
                    </li>
                  </ol>
                  <nav v-if="calls.page.more || calls.page.number > 1" class="usage-pager" aria-label="调用明细分页">
                    <el-button size="small" :disabled="calls.page.loading || calls.page.number === 1" @click="calls.previous">上一页</el-button>
                    <span aria-live="polite">第 {{ calls.page.number }} 页</span>
                    <el-button size="small" :disabled="calls.page.loading || !calls.page.more" @click="calls.next">下一页</el-button>
                  </nav>
                </section>
              </td>
            </tr>
            </template>
          </tbody>
        </table>
        <nav v-if="view === 'instances' && (instances.page.more || instances.page.number > 1)" class="usage-pager" aria-label="单次操作分页">
          <el-button size="small" :disabled="instances.page.loading || instances.page.number === 1" @click="changeInstancePage('previous')">上一页</el-button>
          <span aria-live="polite">第 {{ instances.page.number }} 页</span>
          <el-button size="small" :disabled="instances.page.loading || !instances.page.more" @click="changeInstancePage('next')">下一页</el-button>
        </nav>
      </template>
    </div>
    <p class="usage-note">费用为 DeepSeek 官方服务的人民币估算。对话区分缓存命中与计费时段，OCR 按成功识别的页数计算。<a href="https://api-docs.deepseek.com/zh-cn/quick_start/pricing/" target="_blank" rel="noopener noreferrer">DeepSeek 官方价格</a></p>
    <p class="usage-note">启用费用统计后的调用才有费用记录。未提供的 Token 或费用显示为「—」。</p>
  </section>
</template>

<style scoped>
.model-usage { container-type: inline-size; color: var(--app-text-1); }
.usage-controls { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: var(--space-sm); }
.usage-results { margin-top: var(--space-md); }
.usage-period, .usage-note { margin: var(--space-sm) 0; color: var(--app-text-2); font-size: 13px; }
.usage-overview { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--space-sm); margin: 0 0 var(--space-md); }
.usage-overview > div { padding: var(--space-sm) var(--space-md); background: var(--app-bg); border: 1px solid var(--app-border); border-radius: var(--radius-sm); }
.usage-overview dt { font-size: 13px; color: var(--app-text-2); }
.usage-overview dd { margin: 2px 0 0; font-size: 20px; font-weight: 600; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.usage-overview small { font-size: 12px; font-weight: 400; color: var(--app-text-2); }
.usage-note a { color: var(--app-brand); text-decoration: underline; text-underline-offset: 2px; }
.usage-status { margin: var(--space-md) 0 0; padding: var(--space-md); text-align: center; color: var(--app-text-2); border: 1px dashed var(--app-border); border-radius: var(--radius-sm); }
.usage-table { width: 100%; border-collapse: collapse; font-size: 13px; table-layout: fixed; }
.usage-table th, .usage-table td { padding: var(--space-sm); border-bottom: 1px solid var(--app-border-weak); }
.usage-table thead th { font-weight: 600; color: var(--app-text-2); background: var(--app-bg); }
.usage-table thead th:first-child { width: 30%; text-align: left; }
.usage-table thead th:not(:first-child), .usage-table td { text-align: right; }
.usage-table tbody td { vertical-align: top; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.usage-operation { font-weight: 600; text-align: left; overflow-wrap: anywhere; }
.usage-model, .usage-profile { display: block; font-weight: 400; color: var(--app-text-2); }
.usage-profile, .usage-missing, .usage-cell-label { font-size: 12px; color: var(--app-text-2); }
.usage-missing { display: block; margin-top: 2px; }
.usage-cell-label { display: none; }
.usage-views { display: flex; flex-wrap: wrap; width: fit-content; max-width: 100%; margin-bottom: var(--space-sm); }
.usage-filters, .usage-pager, .usage-failure { display: flex; align-items: center; gap: var(--space-sm); flex-wrap: wrap; }
.usage-filters { margin: var(--space-xs) 0; }
.usage-filters .el-select { flex: 1 1 12rem; min-width: 0; max-width: 24rem; }
.usage-filters .el-select:first-child { flex: 0 1 9rem; }
.usage-pager { justify-content: flex-end; margin-top: var(--space-sm); font-size: 13px; }
.usage-failure { color: var(--el-color-danger); font-size: 13px; overflow-wrap: anywhere; }
.usage-link { min-height: 26px; padding: 1px 0; border: 0; background: transparent; color: var(--app-brand-deep);
  font: inherit; text-align: left; text-decoration: underline; text-underline-offset: 3px; cursor: pointer; overflow-wrap: anywhere; }
.usage-link:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 2px; }
.usage-table .usage-expanded > td { padding: var(--space-xs) var(--space-sm) var(--space-md); text-align: left; }
.usage-details { padding: var(--space-sm) var(--space-md); background: var(--app-bg); border-left: 3px solid var(--app-brand); border-radius: var(--radius-sm); }
.usage-details h3 { margin: 0; font-size: 14px; }
.usage-calls { margin: 0; padding: 0; list-style: none; }
.usage-calls li { padding: var(--space-sm) 0; }
.usage-calls li + li { border-top: 1px solid var(--app-border); }
.usage-call-heading { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 4px var(--space-sm); }
.usage-call-heading time, .usage-call-values dt { color: var(--app-text-2); font-size: 12px; }
.usage-call-values { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--space-sm); margin: var(--space-xs) 0 0; }
.usage-call-values dd { margin: 0; }

@container (max-width: 650px) {
  .usage-overview { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .usage-overview > div { padding: var(--space-sm); }
  .usage-overview dd { font-size: 18px; }
}

@container (max-width: 580px) {
  .usage-table, .usage-table tbody { display: block; }
  .usage-table thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  .usage-table tbody tr { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-sm); padding: var(--space-sm); border-bottom: 1px solid var(--app-border); }
  .usage-table .usage-operation { grid-column: 1 / -1; }
  .usage-table .usage-price { grid-column: span 2; }
  .usage-table th, .usage-table td { padding: 0; border: 0; }
  .usage-table tbody td { text-align: left; }
  .usage-cell-label { display: block; }
  .usage-table tbody tr.usage-expanded { display: block; padding: 0; }
  .usage-table .usage-expanded > td { display: block; }
  .usage-call-values { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}

@container (max-width: 320px) {
  .usage-cny-total dt { font-size: 12px; }
  .usage-cny-total dd { font-size: 15px; }
  .usage-table tbody tr { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
