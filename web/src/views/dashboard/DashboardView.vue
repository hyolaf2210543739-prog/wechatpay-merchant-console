<template>
  <div class="page">
    <PageHeader title="仪表盘" description="今日概览与近 30 天趋势。所有金额单位为分，展示时已格式化。">
      <template #actions>
        <el-tag v-if="isMock" type="warning" effect="plain" size="small">Mock 数据</el-tag>
        <el-button :loading="loading" @click="load">
          <AppIcon name="refresh" :size="15" style="margin-right: 6px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert
      v-if="errorMessage"
      :title="errorMessage"
      type="error"
      show-icon
      :closable="false"
    />

    <!-- 今日指标 -->
    <section class="metrics">
      <MetricCard title="今日交易金额" icon="wallet" tone="success">
        <AmountText :cents="today.transactionAmountCents" />
      </MetricCard>
      <MetricCard title="今日退款金额" icon="refund" tone="warning">
        <AmountText :cents="today.refundAmountCents" />
      </MetricCard>
      <MetricCard title="今日实收" icon="check" tone="primary">
        <AmountText :cents="today.netReceivedAmountCents" />
      </MetricCard>
      <MetricCard title="今日手续费" icon="report" tone="info">
        <AmountText :cents="today.feeAmountCents" />
      </MetricCard>
      <MetricCard title="今日订单数" icon="order" tone="primary" :value="`${formatCount(today.orderCount)} 笔`"
        :hint="`退款 ${formatCount(today.refundCount)} 笔 · 退款率 ${formatPercent(today.refundRate)}`" />
    </section>

    <!-- 待办告警 -->
    <section class="alerts">
      <div
        v-for="alert in alertCards"
        :key="alert.key"
        class="alert-card"
        :class="`alert-card--${alert.tone}`"
        role="link"
        tabindex="0"
        @click="goAlert(alert.path)"
        @keyup.enter="goAlert(alert.path)"
      >
        <div class="alert-card__value">{{ formatCount(alert.count) }}</div>
        <div class="alert-card__label">{{ alert.label }}</div>
        <AppIcon :name="alert.icon" :size="18" class="alert-card__icon" />
      </div>
    </section>

    <div class="dashboard-grid">
      <section class="card">
        <div class="card__title">
          交易趋势（近 30 天）
          <small>口径：进入 PAID 的订单金额合计，不扣退款</small>
        </div>
        <BaseChart :option="trendOption" :height="320" :loading="loading" />
      </section>

      <section class="card">
        <div class="card__title">
          商户排行
          <small>按交易金额降序，取前 5</small>
        </div>
        <div v-if="topMerchants.length === 0" class="text-secondary">暂无数据</div>
        <ol v-else class="rank-list">
          <li v-for="(merchant, index) in topMerchants" :key="merchant.merchantId" class="rank-item">
            <span class="rank-item__index" :class="{ 'rank-item__index--top': index < 3 }">{{ index + 1 }}</span>
            <div class="rank-item__main">
              <div class="rank-item__row">
                <span class="rank-item__name text-ellipsis" :title="merchant.merchantName">
                  {{ merchant.merchantName }}
                </span>
                <AmountText :cents="merchant.transactionAmountCents" strong />
              </div>
              <div class="rank-item__row rank-item__row--sub">
                <span>{{ formatCount(merchant.orderCount) }} 笔</span>
                <span>{{ percentOfMax(merchant.transactionAmountCents) }}</span>
              </div>
              <el-progress
                :percentage="percentOfMax(merchant.transactionAmountCents)"
                :show-text="false"
                :stroke-width="6"
                :color="index === 0 ? '#07c160' : '#8ed9b4'"
              />
            </div>
          </li>
        </ol>
      </section>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import MetricCard from '@/components/MetricCard.vue'
import AmountText from '@/components/AmountText.vue'
import BaseChart from '@/components/BaseChart.vue'
import AppIcon from '@/components/AppIcon.vue'
import { fetchDashboard } from '@/api/reports'
import { ApiError } from '@/api/http'
import type { DashboardReport } from '@/api/types'
import { formatCents } from '@/utils/money'
import { formatCount, formatPercent } from '@/utils/format'
import type { EChartsOption } from '@/utils/echarts'

const router = useRouter()
const loading = ref(false)
const errorMessage = ref('')
const isMock = import.meta.env.VITE_USE_MOCK === 'true'

const EMPTY_REPORT: DashboardReport = {
  today: {
    transactionAmountCents: 0,
    refundAmountCents: 0,
    netReceivedAmountCents: 0,
    feeAmountCents: 0,
    refundRate: 0,
    orderCount: 0,
    refundCount: 0,
  },
  trend: [],
  topMerchants: [],
  alerts: { openDiffs: 0, stuckOrders: 0, certsExpiring: 0, pendingRefunds: 0 },
}

const report = ref<DashboardReport>(EMPTY_REPORT)
const today = computed(() => report.value.today)
const topMerchants = computed(() => report.value.topMerchants)

const alertCards = computed(() => [
  { key: 'diffs', label: '待处理对账差异', count: report.value.alerts.openDiffs, icon: 'warning', tone: 'danger', path: '/reconcile' },
  { key: 'stuck', label: '支付中卡单', count: report.value.alerts.stuckOrders, icon: 'clock', tone: 'warning', path: '/orders?status=PAYING' },
  { key: 'certs', label: '证书到期提醒', count: report.value.alerts.certsExpiring, icon: 'key', tone: 'warning', path: '/merchants' },
  { key: 'refunds', label: '待复核退款', count: report.value.alerts.pendingRefunds, icon: 'refund', tone: 'primary', path: '/refunds?status=PENDING_APPROVAL' },
])

/** 金额轴标签：仅用于图表坐标轴，取整到元/万元显示 */
function axisYuanLabel(value: unknown): string {
  const cents = Number(value)
  if (!Number.isFinite(cents)) return ''
  const yuan = cents / 100
  if (Math.abs(yuan) >= 10000) return `${(yuan / 10000).toFixed(1)}万`
  return String(Math.round(yuan))
}

const trendOption = computed<EChartsOption>(() => {
  const dates = report.value.trend.map((point) => point.date)
  const transaction = report.value.trend.map((point) => point.transactionAmountCents)
  const refund = report.value.trend.map((point) => point.refundAmountCents)
  return {
    color: ['#07c160', '#e37318'],
    tooltip: {
      trigger: 'axis',
      valueFormatter: (value) => formatCents(Number(value)),
    },
    legend: { data: ['交易金额', '退款金额'], right: 0, top: 0, icon: 'roundRect', itemHeight: 8 },
    grid: { left: 4, right: 12, top: 34, bottom: 4, containLabel: true },
    xAxis: {
      type: 'category',
      boundaryGap: false,
      data: dates,
      axisLine: { lineStyle: { color: '#e6eaf0' } },
      axisLabel: { color: '#64748b', formatter: (value: string) => value.slice(5) },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: '#f1f4f8' } },
      axisLabel: { color: '#64748b', formatter: axisYuanLabel },
    },
    series: [
      {
        name: '交易金额',
        type: 'line',
        smooth: true,
        showSymbol: false,
        lineStyle: { width: 2 },
        areaStyle: { opacity: 0.12 },
        data: transaction,
      },
      {
        name: '退款金额',
        type: 'line',
        smooth: true,
        showSymbol: false,
        lineStyle: { width: 2 },
        areaStyle: { opacity: 0.08 },
        data: refund,
      },
    ],
  }
})

function percentOfMax(amount: number): number {
  const max = Math.max(...topMerchants.value.map((item) => item.transactionAmountCents), 0)
  if (max <= 0) return 0
  return Math.min(100, Math.round((amount / max) * 100))
}

function goAlert(path: string): void {
  void router.push(path)
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    report.value = await fetchDashboard()
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载仪表盘失败'
    ElMessage.error(errorMessage.value)
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.metrics {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 14px;
}

.alerts {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}

.alert-card {
  position: relative;
  background: #fff;
  border-radius: 10px;
  padding: 14px 16px;
  cursor: pointer;
  border-left: 3px solid transparent;
  box-shadow: 0 1px 2px rgba(16, 24, 40, 0.04), 0 1px 3px rgba(16, 24, 40, 0.06);
  transition: transform 0.12s ease, box-shadow 0.12s ease;
}

.alert-card:hover {
  transform: translateY(-1px);
  box-shadow: 0 6px 16px rgba(16, 24, 40, 0.08);
}

.alert-card--danger {
  border-left-color: #e34d59;
}

.alert-card--warning {
  border-left-color: #e37318;
}

.alert-card--primary {
  border-left-color: #07c160;
}

.alert-card__value {
  font-family: var(--wxmc-mono);
  font-size: 20px;
  font-weight: 600;
}

.alert-card__label {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
  margin-top: 2px;
}

.alert-card__icon {
  position: absolute;
  right: 14px;
  top: 16px;
  color: #cbd5e1;
}

.dashboard-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.75fr) minmax(0, 1fr);
  gap: 16px;
}

.rank-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.rank-item {
  display: flex;
  gap: 12px;
  align-items: flex-start;
}

.rank-item__index {
  width: 22px;
  height: 22px;
  flex: none;
  border-radius: 6px;
  background: #f1f5f9;
  color: #64748b;
  font-size: 12px;
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.rank-item__index--top {
  background: #e8f9f0;
  color: #07c160;
}

.rank-item__main {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.rank-item__row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
}

.rank-item__row--sub {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
}

.rank-item__name {
  font-size: 13px;
  max-width: 62%;
}

@media (max-width: 1280px) {
  .metrics {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .alerts {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .dashboard-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
