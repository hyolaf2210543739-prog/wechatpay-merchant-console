<template>
  <div class="page">
    <PageHeader title="订单中心" description="游标分页 + 虚拟滚动，可筛选状态、商户、金额区间，导出当前结果。">
      <template #actions>
        <el-button v-permission="'order:create'" type="primary" @click="openCreateDialog">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />创建订单
        </el-button>
        <el-button v-permission="'order:export'" :disabled="rows.length === 0" @click="onExport">
          <AppIcon name="download" :size="15" style="margin-right: 5px" />导出 CSV
        </el-button>
        <el-button :loading="loading" @click="reload">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <el-form :model="filters" label-position="top" class="filter-bar" @submit.prevent="reload">
        <el-form-item label="订单状态">
          <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 140px">
            <el-option v-for="item in ORDER_STATUS_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="商户">
          <el-select
            v-model="filters.merchantId"
            placeholder="全部商户"
            clearable
            filterable
            style="width: 220px"
          >
            <el-option
              v-for="merchant in merchants"
              :key="merchant.id"
              :label="merchant.merchantName"
              :value="merchant.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="商户订单号">
          <el-input v-model="filters.outTradeNo" placeholder="支持模糊匹配" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="微信订单号">
          <el-input v-model="filters.transactionId" placeholder="transaction_id" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="创建时间">
          <el-date-picker
            v-model="filters.dateRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            style="width: 240px"
          />
        </el-form-item>
        <el-form-item label="金额区间（元）">
          <div class="amount-range">
            <el-input v-model="amountFrom" placeholder="最小" style="width: 92px" />
            <span class="text-secondary">—</span>
            <el-input v-model="amountTo" placeholder="最大" style="width: 92px" />
          </div>
        </el-form-item>
        <el-form-item label=" ">
          <div class="toolbar__right">
            <el-button type="primary" @click="reload">查询</el-button>
            <el-button @click="resetFilters">重置</el-button>
          </div>
        </el-form-item>
      </el-form>
    </section>

    <section class="card card--flush">
      <div class="list-toolbar">
        <div class="list-toolbar__info">
          <span>已加载 <strong>{{ count }}</strong> 条</span>
          <el-tag v-if="count > VIRTUAL_THRESHOLD" type="primary" effect="plain" size="small">
            虚拟滚动已开启
          </el-tag>
          <span v-if="amountError" class="text-danger">{{ amountError }}</span>
        </div>
        <div class="list-toolbar__hint text-secondary">
          {{ hasMore ? '滚动到底部自动加载更多' : '已加载全部结果' }}
        </div>
      </div>

      <VirtualTable
        ref="tableRef"
        :rows="rows"
        :columns="columns"
        :row-key="rowKey"
        :height="560"
        :loading="loading"
        :threshold="VIRTUAL_THRESHOLD"
        :row-height="46"
        @row-click="goDetail"
        @reach-bottom="loadMore"
      >
        <template #cell-outTradeNo="{ row }">
          <span class="mono link-text">{{ row.outTradeNo }}</span>
        </template>
        <template #cell-merchantName="{ row }">
          <span class="text-ellipsis" :title="row.merchantName">{{ row.merchantName }}</span>
        </template>
        <template #cell-amount="{ row }">
          <AmountText :cents="row.amounts.paidCents" />
        </template>
        <template #cell-status="{ row }">
          <StatusTag kind="orderStatus" :status="row.status" />
        </template>
        <template #cell-payMethod="{ row }">
          <span class="text-secondary">{{ labelOf('payMethod', row.payMethod) }}</span>
        </template>
        <template #cell-source="{ row }">
          <span class="source-cell">
            <el-tag
              v-for="source in row.dataSource"
              :key="source"
              size="small"
              effect="plain"
              :type="dictOf('stateSource', source).effect"
            >
              {{ dictOf('stateSource', source).label }}
            </el-tag>
          </span>
        </template>
        <template #cell-reconcile="{ row }">
          <StatusTag kind="reconcileStatus" :status="row.reconcileStatus" />
        </template>
        <template #cell-createdAt="{ row }">
          <span class="text-secondary text-nowrap">{{ formatDateTime(row.createdAt) }}</span>
        </template>
      </VirtualTable>
    </section>

    <!-- 创建订单 -->
    <el-dialog v-model="createVisible" title="创建订单" width="520px" :close-on-click-modal="false">
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-width="96px">
        <el-form-item label="商户" prop="merchantId">
          <el-select v-model="createForm.merchantId" placeholder="请选择商户" filterable style="width: 100%">
            <el-option
              v-for="merchant in merchants"
              :key="merchant.id"
              :label="`${merchant.merchantName}（${merchant.merchantNo}）`"
              :value="merchant.id"
              :disabled="merchant.status !== 'ENABLED'"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="门店">
          <el-input v-model="createForm.storeId" placeholder="选填，门店 ID" />
        </el-form-item>
        <el-form-item label="金额（元）" prop="amountYuan">
          <el-input v-model="createForm.amountYuan" placeholder="如 12.34">
            <template #prefix>¥</template>
          </el-input>
        </el-form-item>
        <el-form-item label="支付方式" prop="payMethod">
          <el-select v-model="createForm.payMethod" style="width: 100%">
            <el-option v-for="item in PAY_METHOD_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="商品描述" prop="description">
          <el-input v-model="createForm.description" maxlength="120" show-word-limit placeholder="如 堂食消费" />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="金额在提交前已从「元」精确转成整数「分」，不会出现浮点误差。"
      />
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="createLoading" @click="submitCreate">提交</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import VirtualTable from '@/components/VirtualTable.vue'
import { useCursorPagination } from '@/composables/useCursorPagination'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { createOrder, listOrders } from '@/api/orders'
import { ApiError } from '@/api/http'
import type { OrderListQuery, OrderSummary, PayMethod } from '@/api/types'
import type { VirtualColumn } from '@/types/table'
import { dictOf, labelOf, ORDER_STATUS_OPTIONS, PAY_METHOD_OPTIONS } from '@/utils/dict'
import { formatDateTime } from '@/utils/datetime'
import { centsToDecimalString, yuanToCents } from '@/utils/money'
import { exportCsv } from '@/utils/download'
import { dateRangeToIso } from '@/utils/datetime'

/** 超过该行数启用虚拟滚动（企划书 12.7） */
const VIRTUAL_THRESHOLD = 200

const router = useRouter()
const { merchants, ensureLoaded } = useMerchantOptions()

const filters = reactive<{
  status: string
  merchantId: string
  outTradeNo: string
  transactionId: string
  dateRange: [string, string] | null
}>({
  status: '',
  merchantId: '',
  outTradeNo: '',
  transactionId: '',
  dateRange: null,
})

const amountFrom = ref('')
const amountTo = ref('')
const amountError = ref('')

const columns: VirtualColumn[] = [
  { key: 'outTradeNo', title: '商户订单号', width: 190, mono: true },
  { key: 'merchantName', title: '商户', minWidth: 160 },
  { key: 'storeName', title: '门店', width: 110 },
  { key: 'amount', title: '订单金额', width: 130, align: 'right' },
  { key: 'status', title: '状态', width: 96 },
  { key: 'payMethod', title: '支付方式', width: 106 },
  { key: 'source', title: '数据来源', width: 150 },
  { key: 'reconcile', title: '对账', width: 96 },
  { key: 'createdAt', title: '创建时间', width: 168 },
]

function rowKey(row: OrderSummary): string {
  return row.outTradeNo
}

function buildQuery(): OrderListQuery {
  const range = dateRangeToIso(filters.dateRange)
  amountError.value = ''
  let minAmountCents: number | undefined
  let maxAmountCents: number | undefined
  if (amountFrom.value.trim() !== '') {
    const parsed = yuanToCents(amountFrom.value)
    if (parsed === null) amountError.value = '金额下限格式不正确'
    else minAmountCents = parsed
  }
  if (amountTo.value.trim() !== '') {
    const parsed = yuanToCents(amountTo.value)
    if (parsed === null) amountError.value = '金额上限格式不正确'
    else maxAmountCents = parsed
  }
  return {
    status: filters.status as OrderListQuery['status'],
    merchantId: filters.merchantId,
    outTradeNo: filters.outTradeNo.trim(),
    transactionId: filters.transactionId.trim(),
    from: range.from,
    to: range.to,
    minAmountCents,
    maxAmountCents,
  }
}

const {
  items: rows,
  loading,
  nextCursor,
  hasMore,
  count,
  errorMessage,
  loadFirstPage,
  loadMore,
} = useCursorPagination<OrderSummary>((cursor, limit) =>
  listOrders({ ...buildQuery(), cursor, limit }),
)

function reload(): void {
  if (amountError.value) {
    ElMessage.warning(amountError.value)
    return
  }
  void loadFirstPage()
}

function resetFilters(): void {
  filters.status = ''
  filters.merchantId = ''
  filters.outTradeNo = ''
  filters.transactionId = ''
  filters.dateRange = null
  amountFrom.value = ''
  amountTo.value = ''
  reload()
}

function goDetail(row: OrderSummary): void {
  void router.push({ name: 'order-detail', params: { outTradeNo: row.outTradeNo } })
}

function onExport(): void {
  const headers = [
    '商户订单号',
    '微信订单号',
    '商户',
    '门店',
    '订单金额(分)',
    '已退金额(分)',
    '手续费(分)',
    '状态',
    '支付方式',
    '数据来源',
    '对账状态',
    '创建时间',
  ]
  const data = rows.value.map((row) => [
    row.outTradeNo,
    row.transactionId ?? '',
    row.merchantName,
    row.storeName ?? '',
    centsToDecimalString(row.amounts.totalCents),
    centsToDecimalString(row.amounts.refundedCents),
    centsToDecimalString(row.amounts.feeCents),
    labelOf('orderStatus', row.status),
    labelOf('payMethod', row.payMethod),
    row.dataSource.map((source) => labelOf('stateSource', source)).join('/'),
    labelOf('reconcileStatus', row.reconcileStatus),
    formatDateTime(row.createdAt),
  ])
  exportCsv(`orders-${new Date().toISOString().slice(0, 10)}.csv`, headers, data)
  ElMessage.success(`已导出 ${rows.value.length} 条`)
}

/* ---- 创建订单 ---- */
const createVisible = ref(false)
const createLoading = ref(false)
const createFormRef = ref<FormInstance>()
const createForm = reactive({
  merchantId: '',
  storeId: '',
  amountYuan: '',
  payMethod: 'NATIVE' as PayMethod,
  description: '',
})

const createRules: FormRules<typeof createForm> = {
  merchantId: [{ required: true, message: '请选择商户', trigger: 'change' }],
  amountYuan: [
    { required: true, message: '请输入金额', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        const cents = yuanToCents(value)
        if (cents === null) callback(new Error('金额格式不正确，最多两位小数'))
        else if (cents <= 0) callback(new Error('金额必须大于 0'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  payMethod: [{ required: true, message: '请选择支付方式', trigger: 'change' }],
  description: [{ required: true, message: '请输入商品描述', trigger: 'blur' }],
}

function openCreateDialog(): void {
  createForm.merchantId = ''
  createForm.storeId = ''
  createForm.amountYuan = ''
  createForm.payMethod = 'NATIVE'
  createForm.description = ''
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) return
  const amountCents = yuanToCents(createForm.amountYuan)
  if (amountCents === null) {
    ElMessage.error('金额格式不正确')
    return
  }
  createLoading.value = true
  try {
    const result = await createOrder({
      merchantId: createForm.merchantId,
      storeId: createForm.storeId || undefined,
      amountCents,
      payMethod: createForm.payMethod,
      description: createForm.description,
    })
    createVisible.value = false
    ElMessage.success(`订单已创建：${result.outTradeNo}`)
    void router.push({ name: 'order-detail', params: { outTradeNo: result.outTradeNo } })
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建订单失败')
  } finally {
    createLoading.value = false
  }
}

/** 筛选条件变化时清空游标重新拉，避免游标与条件不匹配 */
watch(
  () => [filters.status, filters.merchantId],
  () => {
    if (nextCursor.value !== null) void loadFirstPage()
  },
)

onMounted(async () => {
  await ensureLoaded()
  await loadFirstPage()
})
</script>

<style scoped>
.amount-range {
  display: flex;
  align-items: center;
  gap: 6px;
}

.list-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--wxmc-border);
  gap: 12px;
  flex-wrap: wrap;
}

.list-toolbar__info {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}

.list-toolbar__hint {
  font-size: 12px;
}

.link-text {
  color: var(--el-color-primary);
}

.source-cell {
  display: flex;
  gap: 4px;
  flex-wrap: nowrap;
  overflow: hidden;
}
</style>
