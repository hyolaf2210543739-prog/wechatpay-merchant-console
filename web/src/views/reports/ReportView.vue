<template>
  <div class="page">
    <PageHeader title="报表中心" description="口径唯一：交易额不扣退款，手续费逐笔计算，净入账 = 实收 − 手续费。">
      <template #actions>
        <el-button v-permission="'data:export'" :disabled="rows.length === 0" :loading="exporting" @click="onExport">
          <AppIcon name="download" :size="15" style="margin-right: 5px" />服务端导出 CSV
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
        :value="totalRefundRate"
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
        <el-table-column label="商户" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ nameOf(row.merchantId) }}</template>
        </el-table-column>
        <el-table-column label="商户 ID" width="100">
          <template #default="{ row }"><span class="mono">{{ row.merchantId }}</span></template>
        </el-table-column>
        <el-table-column label="门店 ID" width="100">
          <template #default="{ row }">
            <span class="mono">{{ row.storeId ?? '—' }}</span>
          </template>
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
          <template #default="{ row }">
            <span class="mono">{{ row.refundRate }}</span>
          </template>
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
      <div class="card__title">报表口径说明 <small>后端唯一实现，看板与报表共用</small></div>
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="交易金额">统计周期内状态进入 PAID 的订单金额合计，不扣退款</el-descriptions-item>
        <el-descriptions-item label="退款金额">统计周期内退款成功的金额合计</el-descriptions-item>
        <el-descriptions-item label="实收金额">交易金额 − 退款金额</el-descriptions-item>
        <el-descriptions-item label="手续费">按商户费率逐笔计算后求和，不用总额乘费率</el-descriptions-item>
        <el-descriptions-item label="净入账">实收金额 − 手续费</el-descriptions-item>
        <el-descriptions-item label="退款率">退款金额 ÷ 交易金额（后端格式化为百分比字符串）</el-descriptions-item>
        <el-descriptions-item label="统计时区">统一 Asia/Shanghai</el-descriptions-item>
        <el-descriptions-item label="门店业绩">按订单归属门店统计，跨店订单唯一归属不重复计</el-descriptions-item>
      </el-descriptions>
      <p class="text-secondary conventions-hint">{{ conventions }}</p>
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
import { exportDailyReport, fetchDailyReport } from '@/api/reports'
import { fetchSystemConfig } from '@/api/system'
import { ApiError } from '@/api/http'
import type { DailyRow } from '@/api/types'
import { daysAgoString, todayString } from '@/utils/datetime'
import { formatCount } from '@/utils/format'
import { saveBlob } from '@/utils/download'

const router = useRouter()
const { merchants, ensureLoaded, nameOf } = useMerchantOptions()

type Granularity = 'day' | 'week' | 'month'

const granularity = ref<Granularity>('day')
const dateRange = ref<[string, string]>([daysAgoString(6), todayString()])
const merchantId = ref<number | null>(null)
const loading = ref(false)
const exporting = ref(false)
const errorMessage = ref('')
const conventions = ref('')

interface RowWithKey extends DailyRow {
  rowKey: string
}

const rows = ref<RowWithKey[]>([])

const totals = computed(() => ({
  transactionAmountCents: rows.value.reduce((sum, row) => sum + row.transactionAmountCents, 0),
  refundAmountCents: rows.value.reduce((sum, row) => sum + row.refundAmountCents, 0),
  feeAmountCents: rows.value.reduce((sum, row) => sum + row.feeAmountCents, 0),
  netReceivedAmountCents: rows.value.reduce((sum, row) => sum + row.netReceivedAmountCents, 0),
  orderCount: rows.value.reduce((sum, row) => sum + row.orderCount, 0),
  refundCount: rows.value.reduce((sum, row) => sum + row.refundCount, 0),
}))

/** 合计退款率：先加总再算比率，避免各行百分比相加的偏差 */
const totalRefundRate = computed(() => {
  const denominator = totals.value.transactionAmountCents
  if (denominator === 0) return '0.00%'
  const bp = Math.round((totals.value.refundAmountCents * 10000) / denominator)
  return `${Math.trunc(bp / 100)}.${String(Math.abs(bp % 100)).padStart(2, '0')}%`
})

function onGranularityChange(): void {
  const days = granularity.value === 'day' ? 6 : granularity.value === 'week' ? 29 : 89
  dateRange.value = [daysAgoString(days), todayString()]
  void load()
}

async function load(): Promise<void> {
  if (!dateRange.value || dateRange.value.length !== 2) return
  loading.value = true
  errorMessage.value = ''
  try {
    const data = await fetchDailyReport({
      from: dateRange.value[0],
      to: dateRange.value[1],
      merchantId: merchantId.value ?? undefined,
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
function drillDown(row: DailyRow): void {
  const query: Record<string, string> = { from: row.statDate, to: row.statDate, merchantId: row.merchantId }
  if (row.storeId) query.storeId = String(row.storeId)
  void router.push({ name: 'orders', query })
}

/** 导出走后端 /reports/daily/export，避免前端二次实现口径 */
async function onExport(): Promise<void> {
  if (!dateRange.value) return
  exporting.value = true
  try {
    const { blob, filename } = await exportDailyReport({
      from: dateRange.value[0],
      to: dateRange.value[1],
      merchantId: merchantId.value ?? undefined,
    })
    saveBlob(blob, filename ?? `daily-${dateRange.value[0]}_${dateRange.value[1]}.csv`)
    ElMessage.success('导出已开始下载')
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '导出失败')
  } finally {
    exporting.value = false
  }
}

onMounted(async () => {
  await Promise.all([ensureLoaded(), load()])
  try {
    const config = await fetchSystemConfig()
    conventions.value = `系统约定：${config.conventions}`
  } catch {
    conventions.value = ''
  }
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

.conventions-hint {
  margin: 10px 0 0;
  font-size: 12px;
  line-height: 1.7;
}

@media (max-width: 1280px) {
  .summary-row {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
