<template>
  <div class="page">
    <PageHeader title="订单中心" description="游标分页 + 虚拟滚动；金额一律整数分，状态多选筛选。">
      <template #actions>
        <el-button v-permission="'order:fix'" type="primary" @click="openCreateDialog">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />创建订单
        </el-button>
        <el-button v-permission="'data:export'" :disabled="rows.length === 0" @click="onExport">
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
        <el-form-item label="订单状态（可多选）">
          <el-select
            v-model="filters.status"
            multiple
            collapse-tags
            collapse-tags-tooltip
            placeholder="全部状态"
            style="width: 210px"
          >
            <el-option v-for="item in ORDER_STATUS_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="商户">
          <el-select v-model="filters.merchantId" placeholder="全部商户" clearable filterable style="width: 210px">
            <el-option
              v-for="merchant in merchants"
              :key="merchant.id"
              :label="merchant.merchantName"
              :value="merchant.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="门店">
          <el-select
            v-model="filters.storeId"
            :placeholder="filters.merchantId === null ? '请先选择商户' : '全部门店'"
            :disabled="filters.merchantId === null"
            :loading="storeLoading"
            clearable
            filterable
            style="width: 190px"
          >
            <el-option
              v-for="store in storeOptions"
              :key="store.id"
              :label="`${store.storeName}（${store.storeCode}）`"
              :value="store.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="商户订单号">
          <el-input v-model="filters.outTradeNo" placeholder="支持模糊匹配" clearable style="width: 170px" />
        </el-form-item>
        <el-form-item label="微信订单号">
          <el-input v-model="filters.transactionId" placeholder="transaction_id" clearable style="width: 170px" />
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
        </div>
        <div class="list-toolbar__hint text-secondary">
          {{ hasMore ? '滚动到底部自动加载更多' : '已加载全部结果' }}
        </div>
      </div>

      <VirtualTable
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
          <span class="text-ellipsis" :title="nameOf(row.merchantId)">{{ nameOf(row.merchantId) }}</span>
        </template>
        <template #cell-store="{ row }">
          <span class="text-ellipsis" :title="storeLabel(asOrder(row))">{{ storeLabel(asOrder(row)) }}</span>
        </template>
        <template #cell-amount="{ row }">
          <AmountText :cents="row.amountCents" />
        </template>
        <template #cell-paid="{ row }">
          <AmountText :cents="row.paidAmountCents" muted />
        </template>
        <template #cell-status="{ row }">
          <StatusTag kind="orderStatus" :status="row.status" />
        </template>
        <template #cell-payMethod="{ row }">
          <span class="text-secondary">{{ labelOf('payMethod', row.payMethod) }}</span>
        </template>
        <template #cell-transactionId="{ row }">
          <span class="mono text-secondary">{{ row.transactionId ?? '—' }}</span>
        </template>
        <template #cell-createdAt="{ row }">
          <span class="text-secondary text-nowrap">{{ formatDateTime(row.createdAt) }}</span>
        </template>
      </VirtualTable>
    </section>

    <!-- 创建订单 -->
    <el-dialog v-model="createVisible" title="创建订单" width="540px" :close-on-click-modal="false">
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-width="110px">
        <el-form-item label="商户" prop="merchantId">
          <el-select v-model="createForm.merchantId" placeholder="请选择商户" filterable style="width: 100%">
            <el-option
              v-for="merchant in merchants"
              :key="merchant.id"
              :label="`${merchant.merchantName}（${merchant.merchantNo}）`"
              :value="merchant.id"
              :disabled="merchant.status !== 'ACTIVE'"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="门店">
          <el-select
            v-model="createForm.storeId"
            :placeholder="createForm.merchantId === null ? '请先选择商户' : '选填，默认该商户第一家门店'"
            :disabled="createForm.merchantId === null"
            :loading="createStoreLoading"
            clearable
            filterable
            style="width: 100%"
          >
            <el-option
              v-for="store in createStoreOptions"
              :key="store.id"
              :label="`${store.storeName}（${store.storeCode}）`"
              :value="store.id"
            />
          </el-select>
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
        <el-form-item v-if="createForm.payMethod === 'JSAPI'" label="付款人 openid" prop="payerOpenId">
          <el-input v-model="createForm.payerOpenId" placeholder="JSAPI 支付必填" />
        </el-form-item>
        <el-form-item label="商品描述">
          <el-input v-model="createForm.description" maxlength="120" show-word-limit placeholder="如 堂食消费" />
        </el-form-item>
        <el-form-item label="附加数据">
          <el-input v-model="createForm.attach" placeholder="选填，原样回传给渠道" />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="金额在提交前已从「元」精确转成整数「分」；回调地址由服务端配置决定，无需前端传 notifyUrl。"
      />
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="createLoading" @click="submitCreate">提交</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import VirtualTable from '@/components/VirtualTable.vue'
import { useCursorPagination } from '@/composables/useCursorPagination'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { useStoreOptions } from '@/composables/useStoreOptions'
import { createOrder, listOrders } from '@/api/orders'
import { ApiError } from '@/api/http'
import type { OrderListQuery, OrderView, PayMethod } from '@/api/types'
import type { VirtualColumn } from '@/types/table'
import { labelOf, ORDER_STATUS_OPTIONS, PAY_METHOD_OPTIONS } from '@/utils/dict'
import { dateRangeToIso, formatDateTime } from '@/utils/datetime'
import { centsToDecimalString, yuanToCents } from '@/utils/money'
import { exportCsv } from '@/utils/download'

/** 超过该行数启用虚拟滚动（企划书 12.7） */
const VIRTUAL_THRESHOLD = 200

const router = useRouter()
const { merchants, ensureLoaded, nameOf } = useMerchantOptions()

const filters = reactive<{
  status: string[]
  merchantId: number | null
  storeId: number | null
  outTradeNo: string
  transactionId: string
  dateRange: [string, string] | null
}>({
  status: [],
  merchantId: null,
  storeId: null,
  outTradeNo: '',
  transactionId: '',
  dateRange: null,
})

/**
 * 门店下拉依赖商户：先选商户才能选门店（后端 /stores 的 merchantId 必填）。
 * 必须声明在 filters 之后：useStoreOptions 内部会立刻 watch(merchantId)，
 * 提前声明会在模块求值阶段读到还没初始化的 filters（TDZ 报错）。
 */
const selectedMerchantId = computed<number | null>(() => filters.merchantId)
const {
  stores: storeOptions,
  loading: storeLoading,
  nameOf: storeNameOf,
} = useStoreOptions(selectedMerchantId, true)

const columns: VirtualColumn[] = [
  { key: 'outTradeNo', title: '商户订单号', width: 190, mono: true },
  { key: 'merchantName', title: '商户', minWidth: 160 },
  { key: 'store', title: '门店', width: 150 },
  { key: 'amount', title: '订单金额', width: 125, align: 'right' },
  { key: 'paid', title: '实付', width: 115, align: 'right' },
  { key: 'status', title: '状态', width: 106 },
  { key: 'payMethod', title: '支付方式', width: 106 },
  { key: 'transactionId', title: '微信订单号', width: 190, mono: true },
  { key: 'createdAt', title: '创建时间', width: 168 },
]

function rowKey(row: OrderView): string {
  return row.outTradeNo
}

function buildQuery(): OrderListQuery {
  const range = dateRangeToIso(filters.dateRange)
  return {
    status: filters.status,
    merchantId: filters.merchantId ?? undefined,
    storeId: filters.storeId ?? undefined,
    outTradeNo: filters.outTradeNo.trim(),
    transactionId: filters.transactionId.trim(),
    from: range.from,
    to: range.to,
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
} = useCursorPagination<OrderView>((cursor, limit) => listOrders({ ...buildQuery(), cursor, limit }))

function reload(): void {
  void loadFirstPage()
}

function resetFilters(): void {
  filters.status = []
  filters.merchantId = null
  filters.storeId = null
  filters.outTradeNo = ''
  filters.transactionId = ''
  filters.dateRange = null
  reload()
}

function goDetail(row: OrderView): void {
  void router.push({ name: 'order-detail', params: { outTradeNo: row.outTradeNo } })
}

function onExport(): void {
  const headers = [
    '商户订单号',
    '微信订单号',
    '商户ID',
    '门店',
    '门店ID',
    '订单金额(分)',
    '实付(分)',
    '已退(分)',
    '手续费(分)',
    '状态',
    '支付方式',
    '创建时间',
    '支付时间',
  ]
  const data = rows.value.map((row) => [
    row.outTradeNo,
    row.transactionId ?? '',
    row.merchantId,
    storeLabel(row),
    row.storeId ?? '',
    centsToDecimalString(row.amountCents),
    centsToDecimalString(row.paidAmountCents),
    centsToDecimalString(row.refundedAmountCents),
    centsToDecimalString(row.feeAmountCents),
    labelOf('orderStatus', row.status),
    labelOf('payMethod', row.payMethod),
    formatDateTime(row.createdAt),
    formatDateTime(row.paidAt),
  ])
  exportCsv(`orders-${new Date().toISOString().slice(0, 10)}.csv`, headers, data)
  ElMessage.success(`已导出 ${rows.value.length} 条`)
}

/* ---- 创建订单 ---- */
const createVisible = ref(false)
const createLoading = ref(false)
const createFormRef = ref<FormInstance>()
const createForm = reactive({
  merchantId: null as number | null,
  storeId: null as number | null,
  amountYuan: '',
  payMethod: 'NATIVE' as PayMethod,
  payerOpenId: '',
  description: '',
  attach: '',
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
  payerOpenId: [
    {
      validator: (_rule, value: string, callback) => {
        if (createForm.payMethod === 'JSAPI' && value.trim() === '') {
          callback(new Error('JSAPI 支付必须填写 payerOpenId'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
}

const createMerchantId = computed<number | null>(() => createForm.merchantId)
const { stores: createStoreOptions, loading: createStoreLoading } = useStoreOptions(createMerchantId)
/** 换商户后原来选的门店不属于新商户，清掉 */
watch(
  () => createForm.merchantId,
  () => {
    createForm.storeId = null
  },
)

function openCreateDialog(): void {
  createForm.merchantId = null
  createForm.storeId = null
  createForm.amountYuan = ''
  createForm.payMethod = 'NATIVE'
  createForm.payerOpenId = ''
  createForm.description = ''
  createForm.attach = ''
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) return
  const amountCents = yuanToCents(createForm.amountYuan)
  if (amountCents === null || createForm.merchantId === null) {
    ElMessage.error('金额或商户不正确')
    return
  }
  createLoading.value = true
  try {
    const prepay = await createOrder({
      merchantId: createForm.merchantId,
      storeId: createForm.storeId ?? undefined,
      amountCents,
      payMethod: createForm.payMethod,
      description: createForm.description.trim() || undefined,
      payerOpenId: createForm.payMethod === 'JSAPI' ? createForm.payerOpenId.trim() : undefined,
      attach: createForm.attach.trim() || undefined,
    })
    createVisible.value = false
    ElMessage.success(`订单已创建：${prepay.outTradeNo}`)
    void router.push({ name: 'order-detail', params: { outTradeNo: prepay.outTradeNo } })
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建订单失败')
  } finally {
    createLoading.value = false
  }
}

/** 换商户时门店选择失效，必须清空（否则会筛出空结果） */
watch(
  () => filters.merchantId,
  () => {
    filters.storeId = null
  },
)

/** 筛选条件变化时清空游标重新拉，避免游标与条件不匹配 */
watch(
  () => [filters.merchantId, filters.storeId, filters.status.length],
  () => {
    if (nextCursor.value !== null) void loadFirstPage()
  },
)

/**
 * 门店展示：筛了商户时用该商户的门店字典显示名称；
 * 未筛商户（跨商户结果集）时只能显示 #id，避免为此打 N 次 /stores。
 */
function storeLabel(row: OrderView): string {
  if (row.storeId === null || row.storeId === undefined) return '—'
  if (filters.merchantId !== null && row.merchantId === filters.merchantId) {
    return storeNameOf(row.storeId)
  }
  return `#${row.storeId}`
}

/** el-table 插槽 row 是 Element Plus 的 DefaultRow，这里集中收窄一次 */
function asOrder(row: unknown): OrderView {
  return row as OrderView
}

onMounted(async () => {
  await ensureLoaded()
  await loadFirstPage()
})
</script>

<style scoped>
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
</style>
