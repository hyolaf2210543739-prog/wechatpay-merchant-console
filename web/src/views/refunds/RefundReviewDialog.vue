<template>
  <el-dialog
    :model-value="modelValue"
    title="退款复核"
    width="560px"
    :close-on-click-modal="false"
    @update:model-value="(value: boolean) => emit('update:modelValue', value)"
  >
    <template v-if="refund">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="双人复核：复核人必须与发起人不同，通过后立即向微信发起退款，不可撤回。"
        style="margin-bottom: 16px"
      />

      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="退款单号">
          <span class="mono">{{ refund.outRefundNo }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="原订单号">
          <span class="mono">{{ refund.outTradeNo }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="发起人">{{ refund.operatorId ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="退款金额">
          <AmountText :cents="refund.amountCents" strong />
        </el-descriptions-item>
        <el-descriptions-item label="发起时间">{{ formatDateTime(refund.createdAt) }}</el-descriptions-item>
        <el-descriptions-item label="退款原因" :span="2">{{ refund.reason ?? '—' }}</el-descriptions-item>
      </el-descriptions>

      <el-alert
        v-if="isSelfReview"
        class="self-review"
        type="error"
        :closable="false"
        show-icon
        title="你既是发起人又是复核人，后端会直接拒绝（70001 权限不足）。请交给另一位财务。"
      />

      <el-form label-width="84px" style="margin-top: 16px">
        <el-form-item label="复核意见" required>
          <el-input
            v-model="note"
            type="textarea"
            :rows="3"
            maxlength="200"
            show-word-limit
            placeholder="请填写核查结论，例如：已与用户电话确认，商品未发货"
          />
        </el-form-item>
      </el-form>
    </template>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button
        type="primary"
        :loading="submitting"
        :disabled="isSelfReview"
        @click="submit"
      >
        确认通过并退款
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import AmountText from '@/components/AmountText.vue'
import { approveRefund } from '@/api/refunds'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import type { RefundView } from '@/api/types'
import { formatDateTime } from '@/utils/datetime'

const props = defineProps<{
  modelValue: boolean
  refund: RefundView | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  approved: [outRefundNo: string]
}>()

const auth = useAuthStore()
const note = ref('')
const submitting = ref(false)

/** 双人复核：后端按 operatorId 判断，前端提前提示，避免点了才报错 */
const isSelfReview = computed(
  () =>
    !!props.refund &&
    !!props.refund.operatorId &&
    props.refund.operatorId === `U${auth.user?.userId ?? ''}`,
)

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) note.value = ''
  },
)

async function submit(): Promise<void> {
  if (!props.refund) return
  if (note.value.trim() === '') {
    ElMessage.warning('请填写复核意见')
    return
  }
  submitting.value = true
  try {
    await approveRefund(props.refund.outRefundNo, note.value.trim())
    ElMessage.success(`退款单 ${props.refund.outRefundNo} 已复核通过`)
    emit('approved', props.refund.outRefundNo)
    emit('update:modelValue', false)
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '复核失败')
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.self-review {
  margin-top: 14px;
}
</style>
