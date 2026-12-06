<template>
  <el-dialog
    :model-value="modelValue"
    title="处理对账差异"
    width="580px"
    :close-on-click-modal="false"
    @update:model-value="(value: boolean) => emit('update:modelValue', value)"
  >
    <template v-if="diff">
      <el-descriptions :column="1" border size="small">
        <el-descriptions-item label="差异码">
          <StatusTag kind="diffCode" :status="diff.diffCode" />
          <span class="diff-label">{{ diff.diffCodeLabel }}</span>
          <el-tag v-if="diff.assetLossRisk" size="small" type="danger" effect="dark">资损风险</el-tag>
          <el-tag v-if="diff.autoFixable" size="small" type="success" effect="plain">可自动修正</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="商户订单号">
          <span class="mono">{{ diff.outTradeNo ?? '—' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="退款单号">
          <span class="mono">{{ diff.outRefundNo ?? '—' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="渠道单号">
          <span class="mono">{{ diff.channelTxnId ?? '—' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="金额对比">
          <span class="amount-compare">
            本地 <AmountText :cents="diff.localAmountCents" />
            <span class="text-secondary">vs</span>
            渠道 <AmountText :cents="diff.channelAmountCents" />
            <span v-if="diff.amountGapCents" class="text-danger">
              （差额 <AmountText :cents="diff.amountGapCents" />）
            </span>
          </span>
        </el-descriptions-item>
        <el-descriptions-item label="差异说明">{{ diff.detail }}</el-descriptions-item>
      </el-descriptions>

      <el-alert
        v-if="diff.diffCode === 'D03'"
        class="rule-alert"
        type="error"
        :closable="false"
        show-icon
        title="D03 金额不符属于资损风险，按规则只允许「冻结待人工核查」或「结案」，禁止自动修正。"
      />

      <el-form label-width="84px" style="margin-top: 16px">
        <el-form-item label="处理动作" required>
          <el-radio-group v-model="action">
            <el-radio v-for="item in actionOptions" :key="item" :value="item">
              {{ labelOf('handleAction', item) }}
            </el-radio>
          </el-radio-group>
          <div class="text-secondary" style="font-size: 12px; width: 100%">
            可选动作由后端白名单按差异码限定（与 <code>/reconcile/actions</code> 一致）
          </div>
        </el-form-item>
        <el-form-item label="处理备注" :required="action === 'IGNORE'">
          <el-input
            v-model="note"
            type="textarea"
            :rows="3"
            maxlength="200"
            show-word-limit
            placeholder="写清依据，例如：已核对渠道账单第 12 行，属重复推送"
          />
        </el-form-item>
      </el-form>

      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="处理记录会写入审计日志（含处理人与备注），修正以补录/冲正实现。"
      />
    </template>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="submitting" @click="submit">提交处理</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import StatusTag from '@/components/StatusTag.vue'
import AmountText from '@/components/AmountText.vue'
import { handleDiff } from '@/api/reconcile'
import { ApiError } from '@/api/http'
import type { DiffHandleAction, ReconcileDiffView } from '@/api/types'
import { DIFF_CODE_RULES, labelOf } from '@/utils/dict'

const props = defineProps<{
  modelValue: boolean
  diff: ReconcileDiffView | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  handled: []
}>()

const action = ref<DiffHandleAction>('IGNORE')
const note = ref('')
const submitting = ref(false)

/** 动作白名单与后端 ReconcileApplicationService.allowedActions 完全一致 */
const actionOptions = computed<DiffHandleAction[]>(() => {
  const code = props.diff?.diffCode
  const rules = code ? DIFF_CODE_RULES[code] : undefined
  return (rules?.actions ?? ['IGNORE']) as DiffHandleAction[]
})

watch(
  () => props.modelValue,
  (visible) => {
    if (!visible) return
    note.value = ''
    action.value = actionOptions.value[0] ?? 'IGNORE'
  },
)

async function submit(): Promise<void> {
  if (!props.diff) return
  if (action.value === 'IGNORE' && note.value.trim() === '') {
    ElMessage.warning('结案必须填写理由')
    return
  }
  submitting.value = true
  try {
    await handleDiff(props.diff.batchId, props.diff.id, {
      action: action.value,
      note: note.value.trim() || undefined,
    })
    ElMessage.success('差异已处理')
    emit('handled')
    emit('update:modelValue', false)
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '处理失败')
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.diff-label {
  margin: 0 8px;
  font-size: 13px;
}

.amount-compare {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.rule-alert {
  margin-top: 14px;
}
</style>
