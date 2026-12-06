<template>
  <div class="page">
    <PageHeader title="商户管理" description="多商户号接入、费率、子商户 AppID 绑定与启停用（列表返回纯数组，最多 100 条）。">
      <template #actions>
        <el-button v-permission="'merchant:manage'" type="primary" @click="openCreate">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />新增商户
        </el-button>
        <el-button :loading="loading" @click="reload">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="reload">
        <el-form-item label="关键词">
          <el-input
            v-model="keyword"
            placeholder="商户名 / 商户号 / 联系人"
            clearable
            style="width: 240px"
            @keyup.enter="reload"
          />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="status" placeholder="全部" clearable style="width: 140px">
            <el-option v-for="item in MERCHANT_STATUS_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label=" ">
          <el-button type="primary" @click="reload">查询</el-button>
          <el-button @click="reset">重置</el-button>
        </el-form-item>
      </el-form>
    </section>

    <section class="card card--flush">
      <el-table
        v-loading="loading"
        :data="items"
        row-key="id"
        stripe
        style="width: 100%"
        @row-click="(row: MerchantView) => goDetail(row.id)"
      >
        <el-table-column prop="merchantNo" label="商户号" width="140">
          <template #default="{ row }"><span class="mono">{{ row.merchantNo }}</span></template>
        </el-table-column>
        <el-table-column prop="merchantName" label="商户名称" min-width="200" show-overflow-tooltip />
        <el-table-column label="类型" width="120">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="dictOf('merchantType', row.merchantType).effect">
              {{ labelOf('merchantType', row.merchantType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }"><StatusTag kind="merchantStatus" :status="row.status" /></template>
        </el-table-column>
        <el-table-column label="费率" width="100" align="right" class-name="num-cell">
          <template #default="{ row }">
            <span class="mono">{{ row.feeRatePercent }}</span>
          </template>
        </el-table-column>
        <el-table-column label="子商户 AppID" width="190">
          <template #default="{ row }">
            <span v-if="row.subAppIdBound" class="mono">{{ row.subAppId }}</span>
            <el-tag v-else size="small" effect="plain" type="info">未绑定</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="停用原因" width="150" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="text-secondary">{{ row.disabledReason ?? '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="更新时间" width="170">
          <template #default="{ row }">
            <span class="text-secondary">{{ formatDateTime(row.updatedAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="230" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click.stop="goDetail(row.id)">详情</el-button>
            <el-button
              v-permission="'merchant:manage'"
              link
              type="primary"
              size="small"
              @click.stop="openFeeDialog(row as MerchantView)"
            >
              改费率
            </el-button>
            <el-button
              v-if="row.status === 'ACTIVE'"
              v-permission="'merchant:manage'"
              link
              type="danger"
              size="small"
              @click.stop="openDisableDialog(row as MerchantView)"
            >
              停用
            </el-button>
            <el-button
              v-else
              v-permission="'merchant:manage'"
              link
              type="success"
              size="small"
              @click.stop="onEnable(row as MerchantView)"
            >
              启用
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="没有符合条件的商户" />
        </template>
      </el-table>

      <div class="list-foot">
        <span class="text-secondary">共 {{ items.length }} 个商户（后端 limit 上限 100）</span>
      </div>
    </section>

    <!-- 新增商户 -->
    <el-dialog v-model="createVisible" title="新增商户" width="560px" :close-on-click-modal="false">
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-width="120px">
        <el-form-item label="商户号" prop="merchantNo">
          <el-input v-model="createForm.merchantNo" placeholder="微信支付商户号，如 1900001234" />
        </el-form-item>
        <el-form-item label="商户名称" prop="merchantName">
          <el-input v-model="createForm.merchantName" placeholder="营业执照名称" />
        </el-form-item>
        <el-form-item label="商户类型" prop="merchantType">
          <el-select v-model="createForm.merchantType" style="width: 100%">
            <el-option v-for="item in MERCHANT_TYPE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="createForm.merchantType === 'SUB_MERCHANT'" label="上级服务商 ID" prop="parentMerchantId">
          <el-input v-model="createForm.parentMerchantId" placeholder="服务商商户 ID（数字）" />
        </el-form-item>
        <el-form-item label="费率（%）" prop="feeRatePercent">
          <el-input v-model="createForm.feeRatePercent" placeholder="如 0.60">
            <template #suffix>%</template>
          </el-input>
          <div class="text-secondary" style="font-size: 12px">提交时转成基点整数（0.60% = 60bp），后端范围 0~10000</div>
        </el-form-item>
        <el-form-item label="AppID">
          <el-input v-model="createForm.appId" placeholder="选填，服务商模式下为服务商 AppID" />
        </el-form-item>
        <el-form-item label="子商户 AppID">
          <el-input v-model="createForm.subAppId" placeholder="选填，可在详情页再绑定" />
        </el-form-item>
        <el-form-item label="联系人">
          <el-input v-model="createForm.contactName" placeholder="选填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">提交</el-button>
      </template>
    </el-dialog>

    <!-- 改费率 -->
    <el-dialog v-model="feeVisible" title="调整费率" width="420px" :close-on-click-modal="false">
      <el-form label-width="96px">
        <el-form-item label="商户">
          <span>{{ feeTarget?.merchantName }}</span>
        </el-form-item>
        <el-form-item label="当前费率">
          <span class="mono">{{ feeTarget?.feeRatePercent }}</span>
        </el-form-item>
        <el-form-item label="新费率（%）" required>
          <el-input v-model="feeInput" placeholder="如 0.55">
            <template #suffix>%</template>
          </el-input>
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="费率变更会写入审计日志，历史订单手续费不回溯重算。"
      />
      <template #footer>
        <el-button @click="feeVisible = false">取消</el-button>
        <el-button type="primary" :loading="feeSaving" @click="submitFee">保存</el-button>
      </template>
    </el-dialog>

    <!-- 停用 -->
    <el-dialog v-model="disableVisible" title="停用商户" width="440px" :close-on-click-modal="false">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="停用后该商户无法发起新交易，已支付订单仍可退款。"
        style="margin-bottom: 14px"
      />
      <el-form label-width="84px">
        <el-form-item label="停用原因" required>
          <el-input v-model="disableReason" type="textarea" :rows="3" maxlength="120" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="disableVisible = false">取消</el-button>
        <el-button type="danger" :loading="disabling" @click="submitDisable">确认停用</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import {
  createMerchant,
  disableMerchant,
  enableMerchant,
  listMerchants,
  updateMerchant,
} from '@/api/merchants'
import { ApiError } from '@/api/http'
import type { MerchantStatus, MerchantType, MerchantView } from '@/api/types'
import { dictOf, labelOf, MERCHANT_STATUS_OPTIONS, MERCHANT_TYPE_OPTIONS } from '@/utils/dict'
import { formatDateTime } from '@/utils/datetime'

const router = useRouter()

const keyword = ref('')
const status = ref('')
const items = ref<MerchantView[]>([])
const loading = ref(false)
const errorMessage = ref('')

async function reload(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    items.value = await listMerchants({
      keyword: keyword.value.trim(),
      status: status.value as MerchantStatus | '',
      limit: 100,
    })
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载商户失败'
    items.value = []
  } finally {
    loading.value = false
  }
}

function reset(): void {
  keyword.value = ''
  status.value = ''
  void reload()
}

function goDetail(id: number): void {
  void router.push({ name: 'merchant-detail', params: { id: String(id) } })
}

/* ---- 新增 ---- */
const createVisible = ref(false)
const creating = ref(false)
const createFormRef = ref<FormInstance>()
const createForm = reactive({
  merchantNo: '',
  merchantName: '',
  merchantType: 'SUB_MERCHANT' as MerchantType,
  parentMerchantId: '',
  feeRatePercent: '0.60',
  appId: '',
  subAppId: '',
  contactName: '',
})

const createRules: FormRules<typeof createForm> = {
  merchantNo: [
    { required: true, message: '请输入商户号', trigger: 'blur' },
    { pattern: /^\d{6,20}$/, message: '商户号应为 6~20 位数字', trigger: 'blur' },
  ],
  merchantName: [{ required: true, message: '请输入商户名称', trigger: 'blur' }],
  merchantType: [{ required: true, message: '请选择商户类型', trigger: 'change' }],
  parentMerchantId: [
    {
      validator: (_rule, value: string, callback) => {
        if (createForm.merchantType !== 'SUB_MERCHANT') {
          callback()
          return
        }
        if (!/^\d+$/.test(value.trim())) callback(new Error('子商户必须填写上级服务商 ID（数字）'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  feeRatePercent: [
    { required: true, message: '请输入费率', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        const percent = Number(value)
        if (!Number.isFinite(percent) || percent < 0 || percent > 100) {
          callback(new Error('费率应在 0~100 之间'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
}

function openCreate(): void {
  createForm.merchantNo = ''
  createForm.merchantName = ''
  createForm.merchantType = 'SUB_MERCHANT'
  createForm.parentMerchantId = ''
  createForm.feeRatePercent = '0.60'
  createForm.appId = ''
  createForm.subAppId = ''
  createForm.contactName = ''
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) return
  // 百分比 → 基点：0.60% = 60bp，整数运算避免浮点误差
  const feeRateBp = Math.round(Number(createForm.feeRatePercent) * 100)
  creating.value = true
  try {
    await createMerchant({
      merchantNo: createForm.merchantNo.trim(),
      merchantName: createForm.merchantName.trim(),
      merchantType: createForm.merchantType,
      parentMerchantId:
        createForm.merchantType === 'SUB_MERCHANT' && createForm.parentMerchantId.trim() !== ''
          ? Number(createForm.parentMerchantId)
          : undefined,
      feeRateBp,
      appId: createForm.appId.trim() || undefined,
      subAppId: createForm.subAppId.trim() || undefined,
      contactName: createForm.contactName.trim() || undefined,
    })
    createVisible.value = false
    ElMessage.success('商户已创建，状态为待开通')
    await reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建商户失败')
  } finally {
    creating.value = false
  }
}

/* ---- 改费率 ---- */
const feeVisible = ref(false)
const feeSaving = ref(false)
const feeTarget = ref<MerchantView | null>(null)
const feeInput = ref('')

function openFeeDialog(row: MerchantView): void {
  feeTarget.value = row
  feeInput.value = (row.feeRateBp / 100).toFixed(2)
  feeVisible.value = true
}

async function submitFee(): Promise<void> {
  if (!feeTarget.value) return
  const percent = Number(feeInput.value)
  if (!Number.isFinite(percent) || percent < 0 || percent > 100) {
    ElMessage.warning('费率应在 0~100 之间')
    return
  }
  feeSaving.value = true
  try {
    await updateMerchant(feeTarget.value.id, { feeRateBp: Math.round(percent * 100) })
    ElMessage.success('费率已更新')
    feeVisible.value = false
    await reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '更新费率失败')
  } finally {
    feeSaving.value = false
  }
}

/* ---- 启停用 ---- */
const disableVisible = ref(false)
const disabling = ref(false)
const disableReason = ref('')
const disableTarget = ref<MerchantView | null>(null)

function openDisableDialog(row: MerchantView): void {
  disableTarget.value = row
  disableReason.value = ''
  disableVisible.value = true
}

async function submitDisable(): Promise<void> {
  if (!disableTarget.value) return
  if (disableReason.value.trim() === '') {
    ElMessage.warning('请填写停用原因')
    return
  }
  disabling.value = true
  try {
    await disableMerchant(disableTarget.value.id, disableReason.value.trim())
    ElMessage.success('商户已停用')
    disableVisible.value = false
    await reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '停用失败')
  } finally {
    disabling.value = false
  }
}

async function onEnable(row: MerchantView): Promise<void> {
  try {
    await enableMerchant(row.id)
    ElMessage.success('商户已启用')
    await reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '启用失败')
  }
}

onMounted(reload)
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

.card--flush :deep(.el-table) {
  --el-table-border-color: transparent;
}

.card--flush :deep(.el-table__row) {
  cursor: pointer;
}
</style>
