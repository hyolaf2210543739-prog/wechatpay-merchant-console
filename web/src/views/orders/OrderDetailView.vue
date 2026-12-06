<template>
  <div class="page">
    <PageHeader
      :title="order ? `订单 ${order.outTradeNo}` : '订单详情'"
      description="逐笔金额拆解、状态时间线与关联退款，所有金额均为整数分。"
      back
    >
      <template #badge>
        <StatusTag v-if="order" kind="orderStatus" :status="order.status" />
      </template>
      <template #actions>
        <el-button
          v-permission="'order:query'"
          :disabled="!order"
          :loading="querying"
          @click="onQueryChannel"
        >
          <AppIcon name="search" :size="15" style="margin-right: 5px" />主动查单
        </el-button>
        <el-button
          v-permission="'refund:create'"
          type="primary"
          :disabled="!canRefund"
          @click="openRefundDialog"
        >
          <AppIcon name="refund" :size="15" style="margin-right: 5px" />发起退款
        </el-button>
        <el-button v-permission="'order:close'" type="danger" plain :disabled="!canClose" @click="openCloseDialog">
          关闭订单
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <el-skeleton v-if="loading && !order" :rows="8" animated />

    <template v-if="order">
      <!-- 可核对性徽标 -->
      <section class="card trace-card">
        <DataSourceBadge
          :sources="order.dataSource"
          :reconcile-status="order.reconcileStatus"
          :batch-id="order.reconcileBatchId"
        />
        <div class="trace-card__right">
          <el-button
            v-if="order.reconcileBatchId"
            link
            type="primary"
            @click="goBatch"
          >
            查看对账批次 {{ order.reconcileBatchId }}
          </el-button>
          <span class="text-secondary">对账口径：T+1 账单全量比对</span>
        </div>
      </section>

      <div class="detail-grid">
        <!-- 金额拆解 -->
        <section class="card">
          <div class="card__title">金额拆解 <small>单位：分（展示为元）</small></div>
          <div class="amount-hero">
            <div class="amount-hero__label">订单金额</div>
            <div class="amount-hero__value">
              <AmountText :cents="order.amounts.totalCents" strong />
            </div>
          </div>
          <el-descriptions :column="1" border size="small" class="amount-desc">
            <el-descriptions-item label="用户实付">
              <AmountText :cents="order.amounts.paidCents" />
            </el-descriptions-item>
            <el-descriptions-item label="已退金额">
              <AmountText :cents="order.amounts.refundedCents" />
            </el-descriptions-item>
            <el-descriptions-item label="手续费">
              <AmountText :cents="order.amounts.feeCents" />
              <span class="text-secondary fee-hint">（按商户费率逐笔计算）</span>
            </el-descriptions-item>
            <el-descriptions-item label="净入账">
              <AmountText :cents="order.amounts.netCents" strong />
            </el-descriptions-item>
            <el-descriptions-item label="可退余额">
              <AmountText :cents="refundableCents" />
            </el-descriptions-item>
          </el-descriptions>
        </section>

        <!-- 基础信息 -->
        <section class="card">
          <div class="card__title">基础信息</div>
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="商户订单号">
              <span class="mono">{{ order.outTradeNo }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="微信订单号">
              <span class="mono">{{ order.transactionId ?? '—' }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="商户">
              <el-link type="primary" @click="goMerchant">{{ order.merchantName }}</el-link>
            </el-descriptions-item>
            <el-descriptions-item label="门店">{{ order.storeName ?? '—' }}</el-descriptions-item>
            <el-descriptions-item label="支付方式">
              {{ labelOf('payMethod', order.payMethod) }}
            </el-descriptions-item>
            <el-descriptions-item label="商品描述">{{ order.description }}</el-descriptions-item>
            <el-descriptions-item label="创建时间">{{ formatDateTime(order.createdAt) }}</el-descriptions-item>
            <el-descriptions-item label="支付时间">{{ formatDateTime(order.paidAt) }}</el-descriptions-item>
            <el-descriptions-item label="超时时间">{{ formatDateTime(order.expireAt) }}</el-descriptions-item>
            <el-descriptions-item label="付款人 openid">
              <span class="mono">{{ maskMiddle(order.payerOpenId, 6, 4) }}</span>
            </el-descriptions-item>
            <el-descriptions-item v-if="order.closedReason" label="关单原因" :span="2">
              {{ order.closedReason }}
            </el-descriptions-item>
          </el-descriptions>
        </section>
      </div>

      <div class="detail-grid">
        <!-- 状态时间线 -->
        <section class="card">
          <div class="card__title">状态时间线 <small>每次变更的触发来源可追溯</small></div>
          <el-timeline>
            <el-timeline-item
              v-for="log in order.stateLogs"
              :key="log.id"
              :timestamp="formatDateTime(log.createdAt)"
              placement="top"
              :type="timelineType(log.toStatus)"
              :hollow="log.source !== 'CALLBACK'"
            >
              <div class="timeline-item">
                <div class="timeline-item__head">
                  <StatusTag kind="orderStatus" :status="log.toStatus" />
                  <el-tag size="small" effect="plain" :type="dictOf('stateSource', log.source).effect">
                    来源：{{ dictOf('stateSource', log.source).label }}
                  </el-tag>
                  <span class="text-secondary">操作人：{{ log.operator }}</span>
                </div>
                <p class="timeline-item__remark">{{ log.remark ?? '—' }}</p>
              </div>
            </el-timeline-item>
          </el-timeline>
        </section>

        <!-- 关联退款 -->
        <section class="card">
          <div class="card__title">
            关联退款
            <small>{{ order.refunds.length }} 笔</small>
          </div>
          <el-empty v-if="order.refunds.length === 0" description="暂无退款记录" :image-size="60" />
          <div v-for="refund in order.refunds" :key="refund.outRefundNo" class="refund-item">
            <div class="refund-item__row">
              <span class="mono">{{ refund.outRefundNo }}</span>
              <AmountText :cents="refund.amountCents" />
            </div>
            <div class="refund-item__row refund-item__row--sub">
              <StatusTag kind="refundStatus" :status="refund.status" />
              <span class="text-secondary">{{ refund.reason }}</span>
              <span class="text-secondary">{{ formatDateTime(refund.createdAt) }}</span>
            </div>
          </div>

          <el-collapse v-if="order.channelRawPayload" class="raw-collapse">
            <el-collapse-item title="渠道原始报文（已脱敏）" name="raw">
              <pre class="raw-payload">{{ order.channelRawPayload }}</pre>
            </el-collapse-item>
          </el-collapse>
        </section>
      </div>
    </template>

    <!-- 关单弹窗 -->
    <el-dialog v-model="closeVisible" title="关闭订单" width="440px" :close-on-click-modal="false">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="关单不可撤销。若用户已支付，请改用退款流程。"
        style="margin-bottom: 14px"
      />
      <el-form label-width="84px">
        <el-form-item label="关单原因" required>
          <el-input v-model="closeReason" type="textarea" :rows="3" maxlength="120" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="closeVisible = false">取消</el-button>
        <el-button type="danger" :loading="closing" @click="submitClose">确认关单</el-button>
      </template>
    </el-dialog>

    <!-- 发起退款 -->
    <el-dialog v-model="refundVisible" title="发起退款" width="480px" :close-on-click-modal="false">
      <el-alert
        v-if="refundRequiresApproval"
        type="warning"
        :closable="false"
        show-icon
        title="单笔退款超过 5,000 元，提交后需另一位财务复核才会真正打款。"
        style="margin-bottom: 14px"
      />
      <el-form ref="refundFormRef" :model="refundForm" :rules="refundRules" label-width="96px">
        <el-form-item label="退款金额（元）" prop="amountYuan">
          <el-input v-model="refundForm.amountYuan" placeholder="最多两位小数">
            <template #prefix>¥</template>
          </el-input>
          <div class="text-secondary" style="font-size: 12px">
            当前可退：{{ formatCents(refundableCents) }}
            <el-button link type="primary" size="small" @click="fillFullRefund">全额退款</el-button>
          </div>
        </el-form-item>
        <el-form-item label="退款原因" prop="reason">
          <el-input v-model="refundForm.reason" type="textarea" :rows="3" maxlength="120" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="refundVisible = false">取消</el-button>
        <el-button type="primary" :loading="refunding" @click="submitRefund">提交退款</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import DataSourceBadge from '@/components/DataSourceBadge.vue'
import { closeOrder, getOrderDetail, queryOrder } from '@/api/orders'
import { createRefund } from '@/api/refunds'
import { ApiError } from '@/api/http'
import type { OrderDetail, OrderStatus } from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'
import { formatDateTime } from '@/utils/datetime'
import { formatCents, yuanToCents } from '@/utils/money'
import { maskMiddle } from '@/utils/format'

const route = useRoute()
const router = useRouter()

const order = ref<OrderDetail | null>(null)
const loading = ref(false)
const errorMessage = ref('')
const querying = ref(false)

const outTradeNo = computed(() => String(route.params.outTradeNo ?? ''))

/** 单笔超过 5000 元（500000 分）需双人复核 */
const APPROVAL_THRESHOLD_CENTS = 500000

const refundableCents = computed(() =>
  order.value ? order.value.amounts.paidCents - order.value.amounts.refundedCents : 0,
)

const canRefund = computed(
  () => !!order.value && (order.value.status === 'PAID' || order.value.status === 'REFUNDING') && refundableCents.value > 0,
)

const canClose = computed(
  () => !!order.value && ['CREATED', 'PAYING'].includes(order.value.status),
)

function timelineType(status: OrderStatus): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  const effect = dictOf('orderStatus', status).effect
  return effect === 'primary' ? 'primary' : effect
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    order.value = await getOrderDetail(outTradeNo.value)
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载订单详情失败'
    order.value = null
  } finally {
    loading.value = false
  }
}

async function onQueryChannel(): Promise<void> {
  if (!order.value) return
  querying.value = true
  try {
    const result = await queryOrder(order.value.outTradeNo)
    ElMessage.success(result.message)
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '查单失败')
  } finally {
    querying.value = false
  }
}

/* ---- 关单 ---- */
const closeVisible = ref(false)
const closing = ref(false)
const closeReason = ref('')

function openCloseDialog(): void {
  closeReason.value = ''
  closeVisible.value = true
}

async function submitClose(): Promise<void> {
  if (!order.value) return
  if (closeReason.value.trim() === '') {
    ElMessage.warning('请填写关单原因')
    return
  }
  closing.value = true
  try {
    await closeOrder(order.value.outTradeNo, closeReason.value.trim())
    ElMessage.success('订单已关闭')
    closeVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '关单失败')
  } finally {
    closing.value = false
  }
}

/* ---- 退款 ---- */
const refundVisible = ref(false)
const refunding = ref(false)
const refundFormRef = ref<FormInstance>()
const refundForm = reactive({ amountYuan: '', reason: '' })
const refundAmountCents = computed(() => yuanToCents(refundForm.amountYuan) ?? 0)
const refundRequiresApproval = computed(() => refundAmountCents.value > APPROVAL_THRESHOLD_CENTS)

const refundRules: FormRules<typeof refundForm> = {
  amountYuan: [
    { required: true, message: '请输入退款金额', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        const cents = yuanToCents(value)
        if (cents === null) callback(new Error('金额格式不正确'))
        else if (cents <= 0) callback(new Error('退款金额必须大于 0'))
        else if (cents > refundableCents.value) callback(new Error(`超出可退金额 ${formatCents(refundableCents.value)}`))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  reason: [{ required: true, message: '请填写退款原因', trigger: 'blur' }],
}

function openRefundDialog(): void {
  refundForm.amountYuan = ''
  refundForm.reason = ''
  refundVisible.value = true
}

function fillFullRefund(): void {
  refundForm.amountYuan = (refundableCents.value / 100).toFixed(2)
}

async function submitRefund(): Promise<void> {
  if (!order.value) return
  const valid = await refundFormRef.value?.validate().catch(() => false)
  if (!valid) return
  const amountCents = yuanToCents(refundForm.amountYuan)
  if (amountCents === null) {
    ElMessage.error('金额格式不正确')
    return
  }
  refunding.value = true
  try {
    const result = await createRefund({
      outTradeNo: order.value.outTradeNo,
      amountCents,
      reason: refundForm.reason.trim(),
    })
    refundVisible.value = false
    ElMessage.success(
      result.requiresApproval
        ? `退款单 ${result.outRefundNo} 已提交，等待另一位财务复核`
        : `退款单 ${result.outRefundNo} 已提交`,
    )
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '发起退款失败')
  } finally {
    refunding.value = false
  }
}

function goMerchant(): void {
  if (order.value) void router.push({ name: 'merchant-detail', params: { id: order.value.merchantId } })
}

function goBatch(): void {
  if (order.value?.reconcileBatchId) {
    void router.push({ name: 'reconcile-detail', params: { batchId: order.value.reconcileBatchId } })
  }
}

onMounted(load)
</script>

<style scoped>
.trace-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 18px;
}

.trace-card__right {
  display: flex;
  align-items: center;
  gap: 14px;
  font-size: 12px;
}

.detail-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.35fr);
  gap: 16px;
}

.amount-hero {
  background: linear-gradient(120deg, #e8f9f0, #f4fbf7);
  border-radius: 10px;
  padding: 14px 16px;
  margin-bottom: 14px;
}

.amount-hero__label {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
  margin-bottom: 4px;
}

.amount-hero__value {
  font-size: 26px;
  font-weight: 600;
}

.amount-desc :deep(.el-descriptions__cell) {
  font-size: 13px;
}

.fee-hint {
  font-size: 12px;
  margin-left: 4px;
}

.timeline-item__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.timeline-item__remark {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--wxmc-text-secondary);
}

.refund-item {
  border: 1px solid var(--wxmc-border);
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 10px;
}

.refund-item__row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.refund-item__row--sub {
  margin-top: 6px;
  font-size: 12px;
  justify-content: flex-start;
}

.raw-collapse {
  margin-top: 8px;
}

.raw-payload {
  margin: 0;
  padding: 10px 12px;
  background: #f8fafc;
  border-radius: 6px;
  font-family: var(--wxmc-mono);
  font-size: 12px;
  line-height: 1.6;
  overflow: auto;
  max-height: 260px;
  white-space: pre-wrap;
  word-break: break-all;
}

@media (max-width: 1200px) {
  .detail-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
