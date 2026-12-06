<template>
  <div class="page">
    <PageHeader title="报表中心" description="口径统一：交易额不扣退款，手续费逐笔计算，净入账 = 实收 − 手续费。">
      <template #actions>
        <el-button v-permission="'report:export'" :disabled="rows.length === 0" @click="onExport">
          <AppIcon name="download" :size="15" style="margin-right: 5px" />导出 CSV
        </el-button>
        <el-button :loading="loading" @click="load">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <div class="toolbar">
        <el-radio-group v-model="granularity" @change="onGranularityChange">
          <el-radio-button value="day">近 7 天</el-radio-button>
          <el-radio-button value="week">近 30 天</el-radio-button>
          <el-radio-button value="month">近 90 天</el-radio-button>
        </el-radio-group>

        <div class="filter-inline">
          <el-date-picker
            v-model="dateRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            style="width: 250px"
            @change="load"
          />
          <el-select
            v-model="merchantId"
            placeholder="全部商户"
            clearable
            filterable
            style="width: 200px"
            @change="load"
          >
            <el-option v-for="merchant in merchants" :key="merchant.id" :label="merchant.merchantName" :value="merchant.id" />
          </el-select>
          <el-button type="primary" @click="load">查询</el-button>
        </div>
      </div>
    </section>

    <section class="summary-row">
      <MetricCard title="交易金额" icon="wallet" tone="success">
        <AmountText :cents="totals.transactionAmountCents" />
      </MetricCard>
      <MetricCard title="退款金额" icon="refund" tone="warning">
        <AmountText :cents="totals.refundAmountCents" />
      </MetricCard>
      <MetricCard title="手续费" icon="report" tone="info">
        <AmountText :cents="totals.feeAmountCents" />
      </MetricCard>
      <MetricCard title="净入账" icon="check" tone="primary">
        <AmountText :cents="totals.netReceivedAmountCents" />
      </MetricCard>
      <MetricCard
        title="退款率"
        icon="warning"
        tone="warning"
        :value="formatPercent(totals.transactionAmountCents === 0 ? 0 : totals.refundAmountCents / totals.transactionAmountCents)"
        :hint="`${formatCount(totals.orderCount)} 笔交易 · ${formatCount(totals.refundCount)} 笔退款`"
      />
    </section>

    <section class="card card--flush">
      <div class="list-toolbar">
        <span class="text-secondary">按「日期 × 商户 × 门店」展开，共 {{ rows.length }} 行</span>
        <span class="text-secondary" style="font-size: 12px">
          点击行可下钻到订单明细（明细可导出，并能对上对账单）
        </span>
      </div>
      <el-table
        v-loading="loading"
        :data="rows"
        row-key="rowKey"
        stripe
        size="small"
        style="width: 100%"
        @row-click="drillDown"
      >
        <el-table-column prop="statDate" label="统计日期" width="120" fixed />
        <el-table-column prop="merchantName" label="商户" min-width="170" show-overflow-tooltip />
        <el-table-column label="门店" width="130">
          <template #default="{ row }">{{ row.storeName ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="交易金额" width="130" align="right" class-name="num-cell">
          <template #default="{ row }"><AmountText :cents="row.transactionAmountCents" /></template>
        </el-table-column>
        <el-table-column label="退款金额" width="125" align="right" class-name="num-cell">
          <template #default="{ row }"><AmountText :cents="row.refundAmountCents" /></template>
        </el-table-column>
        <el-table-column label="手续费" width="115" align="right" class-name="num-cell">
          <template #default="{ row }"><AmountText :cents="row.feeAmountCents" /></template>
        </el-table-column>
        <el-table-column label="净入账" width="125" align="right" class-name="num-cell">
          <template #default="{ row }"><AmountText :cents="row.netReceivedAmountCents" /></template>
        </el-table-column>
        <el-table-column label="净结算" width="125" align="right" class-name="num-cell">
          <template #default="{ row }"><AmountText :cents="row.netSettlementAmountCents" /></template>
        </el-table-column>
        <el-table-column label="交易笔数" width="100" align="right" class-name="num-cell">
          <template #default="{ row }">{{ formatCount(row.orderCount) }}</template>
        </el-table-column>
        <el-table-column label="退款笔数" width="100" align="right" class-name="num-cell">
          <template #default="{ row }">{{ formatCount(row.refundCount) }}</template>
        </el-table-column>
        <el-table-column label="退款率" width="100" align="right" class-name="num-cell">
          <template #default="{ row }">{{ formatPercent(row.refundRate) }}</template>
        </el-table-column>
        <el-table-column label="下钻" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click.stop="drillDown(row)">订单明细</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="所选区间没有交易数据" />
        </template>
      </el-table>
    </section>

    <section class="card">
      <div class="card__title">报表口径说明 <small>代码里只有一处实现，报表/看板共用</small></div>
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="交易金额">统计周期内状态进入 PAID 的订单金额合计，不扣退款</el-descriptions-item>
        <el-descriptions-item label="退款金额">统计周期内退款成功的金额合计</el-descriptions-item>
        <el-descriptions-item label="实收金额">交易金额 − 退款金额</el-descriptions-item>
        <el-descriptions-item label="手续费">按商户费率逐笔计算后求和，不用总额乘费率</el-descriptions-item>
        <el-descriptions-item label="净入账">实收金额 − 手续费</el-descriptions-item>
        <el-descriptions-item label="退款率">退款金额 ÷ 交易金额</el-descriptions-item>
        <el-descriptions-item label="统计时区">统一 Asia/Shanghai</el-descriptions-item>
        <el-descriptions-item label="门店业绩">按订单归属门店统计，跨店订单唯一归属不重复计</el-descriptions-item>
      </el-descriptions>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import MetricCard from '@/components/MetricCard.vue'
import AmountText from '@/components/AmountText.vue'
import EmptyState from '@/components/EmptyState.vue'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { fetchDailyReport } from '@/api/reports'
import { ApiError } from '@/api/http'
import type { DailyReportRow } from '@/api/types'
import { dateRangeToIso, daysAgoString, todayString } from '@/utils/datetime'
import { formatCount, formatPercent } from '@/utils/format'
import { centsToDecimalString, sumCents } from '@/utils/money'
import { exportCsv } from '@/utils/download'

const router = useRouter()
const { merchants, ensureLoaded } = useMerchantOptions()

type Granularity = 'day' | 'week' | 'month'

const granularity = ref<Granularity>('day')
const dateRange = ref<[string, string]>([daysAgoString(6), todayString()])
const merchantId = ref('')
const loading = ref(false)
const errorMessage = ref('')

interface RowWithKey extends DailyReportRow {
  rowKey: string
}

const rows = ref<RowWithKey[]>([])

const totals = computed(() => ({
  transactionAmountCents: sumCents(rows.value.map((row) => row.transactionAmountCents)),
  refundAmountCents: sumCents(rows.value.map((row) => row.refundAmountCents)),
  feeAmountCents: sumCents(rows.value.map((row) => row.feeAmountCents)),
  netReceivedAmountCents: sumCents(rows.value.map((row) => row.netReceivedAmountCents)),
  orderCount: rows.value.reduce((sum, row) => sum + row.orderCount, 0),
  refundCount: rows.value.reduce((sum, row) => sum + row.refundCount, 0),
}))

function onGranularityChange(): void {
  const days = granularity.value === 'day' ? 6 : granularity.value === 'week' ? 29 : 89
  dateRange.value = [daysAgoString(days), todayString()]
  void load()
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const range = dateRangeToIso(dateRange.value)
    const data = await fetchDailyReport({
      from: range.from,
      to: range.to,
      merchantId: merchantId.value || undefined,
      granularity: granularity.value,
    })
    rows.value = data.map((row) => ({
      ...row,
      rowKey: `${row.statDate}-${row.merchantId}-${row.storeId ?? 'all'}`,
    }))
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载报表失败'
    rows.value = []
  } finally {
    loading.value = false
  }
}

/** 下钻：带上维度与日期跳到订单明细，保证「报表 → 明细 → 对账单」链路可走通 */
function drillDown(row: DailyReportRow): void {
  const query: Record<string, string> = { from: row.statDate, to: row.statDate, merchantId: row.merchantId }
  if (row.storeId) query.storeId = row.storeId
  void router.push({ name: 'orders', query })
}

function onExport(): void {
  const headers = [
    '统计日期',
    '商户ID',
    '商户名称',
    '门店ID',
    '门店名称',
    '交易金额(分)',
    '退款金额(分)',
    '手续费(分)',
    '净入账(分)',
    '净结算(分)',
    '交易笔数',
    '退款笔数',
    '退款率',
  ]
  const data = rows.value.map((row) => [
    row.statDate,
    row.merchantId,
    row.merchantName,
    row.storeId ?? '',
    row.storeName ?? '',
    centsToDecimalString(row.transactionAmountCents),
    centsToDecimalString(row.refundAmountCents),
    centsToDecimalString(row.feeAmountCents),
    centsToDecimalString(row.netReceivedAmountCents),
    centsToDecimalString(row.netSettlementAmountCents),
    row.orderCount,
    row.refundCount,
    `${(row.refundRate * 100).toFixed(2)}%`,
  ])
  exportCsv(`report-${dateRange.value[0]}_${dateRange.value[1]}.csv`, headers, data)
  ElMessage.success(`已导出 ${rows.value.length} 行`)
}

onMounted(async () => {
  await ensureLoaded()
  await load()
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.filter-inline {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.summary-row {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 14px;
}

.list-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--wxmc-border);
  gap: 12px;
  flex-wrap: wrap;
  font-size: 13px;
}

.card--flush :deep(.el-table__row) {
  cursor: pointer;
}

@media (max-width: 1280px) {
  .summary-row {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
