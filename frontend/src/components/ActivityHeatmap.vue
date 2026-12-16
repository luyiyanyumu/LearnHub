<script setup>
import { computed } from 'vue'
import { Calendar } from '@element-plus/icons-vue'
import { buildActivityCalendar } from '../utils/activityCalendar'

const props = defineProps({
  activity: {
    type: Object,
    default: () => ({ year: new Date().getFullYear(), total: 0, activeDays: 0, max: 0, days: [] }),
  },
  year: { type: Number, required: true },
  years: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  error: { type: Boolean, default: false },
})
const emit = defineEmits(['year-change', 'retry'])

const weekdayLabels = ['一', '', '三', '', '五', '', '']
const calendar = computed(() => buildActivityCalendar(
  props.year, props.activity?.days || [], Number(props.activity?.max) || 0,
))

function cellTitle(cell) {
  if (cell.outside) return `${cell.date}：相邻年份，不计入 ${props.year} 年记录`
  return `${cell.date}：${cell.count ? `${cell.count} 条记录` : '无记录'}`
}

function selectYear(year) {
  if (year === props.year) return
  emit('year-change', year)
}

// 在七月第一周前分段，窄屏可直接折行。每个日期只渲染一次，跨月的周也不会遗漏。
const halves = computed(() => {
  const { weekCount, labels, cells } = calendar.value
  const split = labels[6].week
  return [[0, split], [split, weekCount]].map(([start, end]) => ({
    weeks: end - start,
    labels: labels.filter(item => item.week >= start && item.week < end)
      .map(item => ({ ...item, column: item.week - start + 1 })),
    cells: cells.slice(start * 7, end * 7),
  }))
})
</script>

<template>
  <section class="activity-card" aria-labelledby="activity-title">
    <div class="activity-header">
      <div class="activity-name">
        <h2 id="activity-title"><Calendar aria-hidden="true" />学习记录</h2>
        <span v-if="loading" role="status">正在加载…</span>
        <span v-else-if="!error" class="activity-summary">
          <strong>{{ activity?.total || 0 }}</strong> 条记录 · <strong>{{ activity?.activeDays || 0 }}</strong> 个活跃日
        </span>
      </div>
      <div class="activity-years" role="group" aria-label="学习记录年份选择">
        <button v-for="item in years" :key="item" type="button" :aria-pressed="item === year"
          :class="{ active: item === year }" @click="selectYear(item)">{{ item }}</button>
      </div>
    </div>

    <div v-if="error" class="activity-error" role="alert">
      学习记录暂时加载失败
      <button type="button" @click="emit('retry')">重新加载</button>
    </div>
    <template v-else>
      <div class="activity-layout" :class="{ 'is-loading': loading }" :aria-busy="loading" role="img"
        :aria-label="`${year} 年每天的学习记录，${activity?.activeDays || 0} 个活跃日`">
        <div v-for="(half, i) in halves" :key="i" class="activity-half" :style="{ '--weeks': half.weeks }" aria-hidden="true">
          <div class="activity-weekdays">
            <span v-for="(label, index) in weekdayLabels" :key="index">{{ label }}</span>
          </div>
          <div class="activity-board">
            <div class="activity-months">
              <span v-for="label in half.labels" :key="label.month" :style="{ gridColumn: label.column }">{{ label.month }}</span>
            </div>
            <div class="activity-grid">
              <span v-for="cell in half.cells" :key="cell.key" class="activity-cell"
                :class="[`level-${cell.level}`, { outside: cell.outside }]" :title="cellTitle(cell)" />
            </div>
          </div>
        </div>
      </div>
      <div class="activity-footer">
        <span title="资料上传和智能体提问按条计数">同一笔记或速查卡每天计一次</span>
        <div class="activity-legend" aria-hidden="true">
          少<i v-for="level in [0, 1, 2, 3, 4]" :key="level" class="activity-cell" :class="`level-${level}`" />多
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.activity-card {
  container-type: inline-size;
  padding: 16px 22px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
  background: var(--app-card);
  box-shadow: var(--shadow-sm);
  font-size: 12px;
  color: var(--app-text-3);
  --cell-gap: 3px;
}
.activity-header, .activity-name, h2, .activity-years, .activity-footer, .activity-legend {
  display: flex;
  align-items: center;
}
.activity-header, .activity-footer {
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.activity-header { margin-bottom: 14px; }
.activity-name { gap: 14px; flex-wrap: wrap; }
h2 { margin: 0; gap: 9px; font-size: 16px; color: var(--app-text-1); font-weight: 650; }
h2 svg { width: 19px; height: 19px; color: var(--app-brand); }
.activity-summary strong { color: var(--app-brand-deep); font-size: 14px; }
.activity-years { padding: 3px; background: var(--app-bg); border-radius: var(--radius); gap: 2px; }
button {
  padding: 0 12px;
  height: 28px;
  font: inherit;
  border: 0;
  border-radius: 6px;
  color: var(--app-text-2);
  background: none;
  cursor: pointer;
}
button:hover, .activity-error button { color: var(--app-brand-deep); background: var(--app-brand-soft); }
.activity-years button.active {
  background: var(--app-card);
  box-shadow: var(--shadow-sm);
  color: var(--app-brand-deep);
  font-weight: 700;
}
.activity-layout { display: flex; gap: var(--cell-gap); padding-left: 22px; }
.activity-layout.is-loading { opacity: .5; }
.activity-half { display: flex; position: relative; flex: var(--weeks) 1 0; min-width: 0; }
.activity-weekdays {
  position: absolute;
  inset: 20px auto 0 -22px;
  display: grid;
  grid-template-rows: repeat(7, minmax(0, 1fr));
  gap: var(--cell-gap);
  align-items: center;
  font-size: 11px;
  line-height: 1;
}
.activity-half + .activity-half .activity-weekdays { display: none; }
.activity-board { width: 100%; }
.activity-months, .activity-grid {
  display: grid;
  grid-template-columns: repeat(var(--weeks), minmax(0, 1fr));
  gap: var(--cell-gap);
}
.activity-months { height: 20px; font-size: 11px; white-space: nowrap; }
.activity-grid { grid-auto-flow: column; grid-template-rows: repeat(7, minmax(0, 1fr)); }
.activity-cell {
  display: block;
  aspect-ratio: 1;
  width: 100%;
  border-radius: 3px;
  background: var(--app-code-bg);
}
.activity-cell.level-1 { background: color-mix(in srgb, var(--app-brand) 24%, var(--app-card)); }
.activity-cell.level-2 { background: color-mix(in srgb, var(--app-brand) 47%, var(--app-card)); }
.activity-cell.level-3 { background: color-mix(in srgb, var(--app-brand) 75%, var(--app-card)); }
.activity-cell.level-4 { background: var(--app-brand-deep); }
.activity-cell.outside { visibility: hidden; }
.activity-grid .activity-cell:hover { outline: 1px solid var(--app-text-1); outline-offset: 1px; }
.activity-footer { margin: 12px 0 0 22px; }
.activity-legend { gap: 4px; margin-left: auto; }
.activity-legend .activity-cell { width: 12px; }
@container (max-width: 680px) {
  .activity-layout { flex-direction: column; gap: 14px; --cell-gap: 2px; }
  .activity-half { flex: auto; }
  .activity-half + .activity-half .activity-weekdays { display: grid; }
  .activity-years { width: 100%; }
  .activity-years button { flex: 1; min-width: 0; padding-inline: 0; height: 32px; }
  .activity-footer { margin-left: 0; font-size: 11px; }
  .activity-name { gap: 8px; }
  .activity-cell { border-radius: 2px; }
}
@media (max-width: 680px) {
  .activity-card { padding: 14px 16px; }
  h2 { font-size: 15px; gap: 6px; }
}
</style>
