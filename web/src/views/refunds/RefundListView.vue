<template>
  <div class="page">
    <PageHeader title="退款管理" description="部分退款、多次退款；大额（> 5,000 元）需另一位财务复核。">
      <template #actions>
        <el-button :loading="loading" @click="reload">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="复核规则：单笔退款 ≥ 5,000 元进入「已创建（待复核）」状态，需另一位财务审批；发起人不能自审自批。"
    />

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="reload">
        <el-form-item label="退款状态">
          <el-select v-model="filters.status" multiple collapse-tags placeholder="全部状态" style="width: 200px">
            <el-option v-for="item in REFUND_STATUS_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="商户">
          <el-select v-model="filters.merchantId" placeholder="全部商户" clearable filterable style="width: 200px">
            <el-option v-for="merchant in merchants" :key="merchant.id" :label="merchant.merchantName" :value="merchant.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="退款单号">
          <el-input v-model="filters.outRefundNo" placeholder="模糊匹配" clearable style="width: 170px" />
        </el-form-item>
        <el-form-item label="原订单号">
          <el-input v-model="filters.outTradeNo" placeholder="模糊匹配" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="申请时间">
          <el-date-picker
            v-model="filters.dateRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始"
            end-placeholder="结束"
            style="width: 240px"
          />
        </el-form-item>
        <el-form-item label=" ">
          <el-button type="primary" @click="reload">查询</el-button>
          <el-button @click="reset">重置</el-button>
        </el-form-item>
      </el-form>
    </section>

    <section class="card card--flush">
      <el-table v-loading="loading" :data="items" row-key="outRefundNo" stripe style="width: 100%">
        <el-table-column prop="outRefundNo" label="退款单号" width="210">
          <template #default="{ row }"><span class="mono">{{ row.outRefundNo }}</span></template>
        </el-table-column>
        <el-table-column prop="outTradeNo" label="原订单号" width="190">
          <template #default="{ row }">
            <el-link type="primary" class="mono" @click="goOrder(row.outTradeNo)">
              {{ row.outTradeNo }}
            </el-link>
          </template>
        </el-table-column>
        <el-table-column label="退款金额" width="130" align="right" class-name="num-cell">
          <template #default="{ row }">
            <AmountText :cents="row.amountCents" />
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }"><StatusTag kind="refundStatus" :status="row.status" /></template>
        </el-table-column>
        <el-table-column label="复核" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.requiresApproval" size="small" type="warning" effect="plain">需复核</el-tag>
            <span v-else class="text-secondary">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="退款原因" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.reason ?? '—' }}</template>
        </el-table-column>
        <el-table-column prop="operatorId" label="发起人" width="100">
          <template #default="{ row }"><span class="mono">{{ row.operatorId ?? '—' }}</span></template>
        </el-table-column>
        <el-table-column label="失败码" width="130">
          <template #default="{ row }">
            <span v-if="row.failureCode" class="text-danger mono">{{ row.failureCode }}</span>
            <span v-else class="text-secondary">—</span>
          </template>
        </el-table-column>
        <el-table-column label="申请时间" width="170">
          <template #default="{ row }">
            <span class="text-secondary">{{ formatDateTime(row.createdAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="needsApproval(row as RefundView)"
              v-permission="'refund:approve'"
              link
              type="primary"
              size="small"
              @click="openReview(row as RefundView)"
            >
              复核
            </el-button>
            <el-button
              v-permission="'refund:create'"
              link
              type="primary"
              size="small"
              @click="onQuery(row as RefundView)"
            >
              查退款
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="没有符合条件的退款单" />
        </template>
      </el-table>

      <div class="list-foot">
        <span class="text-secondary">已加载 {{ items.length }} 条</span>
        <el-button v-if="hasMore" :loading="loadingMore" size="small" @click="loadMore">加载更多</el-button>
        <span v-else class="text-secondary">已全部加载</span>
      </div>
    </section>

    <RefundReviewDialog v-model="reviewVisible" :refund="reviewTarget" @approved="onApproved" />
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import RefundReviewDialog from './RefundReviewDialog.vue'
import { useCursorPagination } from '@/composables/useCursorPagination'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { listRefunds, queryRefund } from '@/api/refunds'
import { ApiError } from '@/api/http'
import type { RefundListQuery, RefundView } from '@/api/types'
import { REFUND_STATUS_OPTIONS } from '@/utils/dict'
import { dateRangeToIso, formatDateTime } from '@/utils/datetime'

const route = useRoute()
const router = useRouter()
const { merchants, ensureLoaded } = useMerchantOptions()

const filters = reactive({
  status: [] as string[],
  merchantId: null as number | null,
  outRefundNo: '',
  outTradeNo: '',
  dateRange: null as [string, string] | null,
})

function buildQuery(): RefundListQuery {
  const range = dateRangeToIso(filters.dateRange)
  return {
    status: filters.status,
    merchantId: filters.merchantId ?? undefined,
    outRefundNo: filters.outRefundNo.trim(),
    outTradeNo: filters.outTradeNo.trim(),
    from: range.from,
    to: range.to,
  }
}

const { items, loading, loadingMore, hasMore, errorMessage, loadFirstPage, loadMore } =
  useCursorPagination<RefundView>((cursor, limit) => listRefunds({ ...buildQuery(), cursor, limit }))

/** 待复核：大额退款停留在 CREATED 状态等另一位财务审批 */
function needsApproval(row: RefundView): boolean {
  return row.status === 'CREATED' && row.requiresApproval
}

function reload(): void {
  void loadFirstPage()
}

function reset(): void {
  filters.status = []
  filters.merchantId = null
  filters.outRefundNo = ''
  filters.outTradeNo = ''
  filters.dateRange = null
  reload()
}

function goOrder(outTradeNo: string): void {
  void router.push({ name: 'order-detail', params: { outTradeNo } })
}

/* ---- 复核 ---- */
const reviewVisible = ref(false)
const reviewTarget = ref<RefundView | null>(null)

function openReview(row: RefundView): void {
  reviewTarget.value = row
  reviewVisible.value = true
}

function onApproved(): void {
  reload()
}

async function onQuery(row: RefundView): Promise<void> {
  try {
    const updated = await queryRefund(row.outRefundNo)
    ElMessage.success(`渠道返回状态：${updated.status}`)
    reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '查询退款失败')
  }
}

onMounted(async () => {
  await ensureLoaded()
  const status = route.query.status
  if (typeof status === 'string' && status !== '') filters.status = status.split(',')
  await loadFirstPage()
})
</script>

<style scoped>
.list-foot {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 12px;
  font-size: 13px;
  border-top: 1px solid var(--wxmc-border);
}
</style>
