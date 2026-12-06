<template>
  <div class="page">
    <PageHeader
      :title="merchant ? merchant.merchantName : '商户详情'"
      :description="merchant ? `商户号 ${merchant.merchantNo}` : ''"
      back
    >
      <template #badge>
        <StatusTag v-if="merchant" kind="merchantStatus" :status="merchant.status" />
      </template>
      <template #actions>
        <el-button
          v-if="merchant?.status === 'ENABLED'"
          v-permission="'merchant:disable'"
          type="danger"
          plain
          @click="openDisable"
        >
          停用商户
        </el-button>
        <el-button
          v-else
          v-permission="'merchant:enable'"
          type="success"
          @click="onEnable"
        >
          启用商户
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />
    <el-skeleton v-if="loading && !merchant" :rows="8" animated />

    <template v-if="merchant">
      <section class="card">
        <div class="card__title">基本信息</div>
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="商户号">
            <span class="mono">{{ merchant.merchantNo }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="商户类型">
            <el-tag size="small" effect="plain" :type="dictOf('merchantType', merchant.merchantType).effect">
              {{ labelOf('merchantType', merchant.merchantType) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="状态">
            <StatusTag kind="merchantStatus" :status="merchant.status" />
          </el-descriptions-item>
          <el-descriptions-item label="服务商 AppID">
            <span class="mono">{{ merchant.appId ?? '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="费率">
            <span class="mono">{{ formatBasisPoints(merchant.feeRateBp) }}</span>
            <el-button v-permission="'merchant:update'" link type="primary" size="small" @click="openFee">
              调整
            </el-button>
          </el-descriptions-item>
          <el-descriptions-item label="联系人">{{ merchant.contactName ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="上级商户">
            <span class="mono">{{ merchant.parentMerchantId ?? '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="创建时间">{{ formatDateTime(merchant.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="最近更新">{{ formatDateTime(merchant.updatedAt) }}</el-descriptions-item>
        </el-descriptions>

        <div class="stat-row">
          <div class="stat">
            <div class="stat__label">今日交易额</div>
            <div class="stat__value"><AmountText :cents="merchant.todayAmountCents" /></div>
          </div>
          <div class="stat">
            <div class="stat__label">本月交易额</div>
            <div class="stat__value"><AmountText :cents="merchant.monthAmountCents" /></div>
          </div>
          <div class="stat">
            <div class="stat__label">证书数量</div>
            <div class="stat__value">{{ merchant.certCount }}</div>
          </div>
        </div>
      </section>

      <!-- 子商户 AppID 绑定 -->
      <section class="card">
        <div class="card__title">
          子商户 AppID 绑定
          <small>openid 是 per-appid 的，绑定正确才能拿到同一个用户身份</small>
        </div>
        <div class="subappid-row">
          <div>
            <span class="text-secondary">当前绑定：</span>
            <span v-if="merchant.subAppIdBound" class="mono">{{ merchant.subAppId }}</span>
            <el-tag v-else size="small" type="info" effect="plain">未绑定</el-tag>
          </div>
          <el-button
            v-permission="'merchant:subappid'"
            type="primary"
            plain
            size="small"
            @click="openBindSubAppId"
          >
            {{ merchant.subAppIdBound ? '改绑 AppID' : '绑定 AppID' }}
          </el-button>
        </div>
      </section>

      <!-- 商户证书 -->
      <section class="card">
        <div class="card__title">
          商户 API 证书
          <small>私钥仅在后端加密落库，前端不回显任何密钥内容</small>
        </div>
        <div class="toolbar">
          <span class="text-secondary">{{ certs.length }} 张证书</span>
          <div class="toolbar__right">
            <el-button
              v-permission="'merchant:cert:manage'"
              type="primary"
              size="small"
              @click="openCertDialog"
            >
              <AppIcon name="plus" :size="14" style="margin-right: 4px" />上传证书
            </el-button>
            <el-button v-permission="'merchant:cert:view'" size="small" :loading="certLoading" @click="loadCerts">
              刷新
            </el-button>
          </div>
        </div>

        <el-table v-loading="certLoading" :data="certs" size="small" style="margin-top: 12px">
          <el-table-column prop="serialNo" label="证书序列号" min-width="240">
            <template #default="{ row }"><span class="mono">{{ row.serialNo }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }"><StatusTag kind="certStatus" :status="row.status" /></template>
          </el-table-column>
          <el-table-column label="生效时间" width="170">
            <template #default="{ row }">{{ formatDateTime(row.notBefore) }}</template>
          </el-table-column>
          <el-table-column label="到期时间" width="190">
            <template #default="{ row }">
              <span>{{ formatDateTime(row.notAfter) }}</span>
              <el-tag v-if="expiringSoon(row.notAfter)" size="small" type="warning" effect="plain" style="margin-left: 6px">
                {{ daysUntil(row.notAfter) }} 天
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="180" fixed="right">
            <template #default="{ row }">
              <el-button
                v-permission="'merchant:cert:manage'"
                link
                type="primary"
                size="small"
                :disabled="row.status === 'REVOKED'"
                @click="onRotate(row)"
              >
                轮换
              </el-button>
              <el-button
                v-permission="'merchant:cert:manage'"
                link
                type="danger"
                size="small"
                :disabled="row.status === 'REVOKED'"
                @click="openRevoke(row)"
              >
                吊销
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="该商户还没有上传证书" />
          </template>
        </el-table>
      </section>

      <!-- 平台证书 -->
      <section class="card">
        <div class="card__title">
          微信平台证书
          <small>用于校验回调验签，由后端定时下载</small>
        </div>
        <el-table :data="platformCerts" size="small">
          <el-table-column prop="serialNo" label="序列号" min-width="280">
            <template #default="{ row }"><span class="mono">{{ row.serialNo }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }"><StatusTag kind="certStatus" :status="row.status" /></template>
          </el-table-column>
          <el-table-column label="到期时间" width="180">
            <template #default="{ row }">{{ formatDateTime(row.notAfter) }}</template>
          </el-table-column>
          <el-table-column label="拉取时间" width="180">
            <template #default="{ row }">
              <span class="text-secondary">{{ formatDateTime(row.fetchedAt) }}</span>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="暂无平台证书" />
          </template>
        </el-table>
      </section>
    </template>

    <!-- 改费率 -->
    <el-dialog v-model="feeVisible" title="调整费率" width="420px" :close-on-click-modal="false">
      <el-form label-width="96px">
        <el-form-item label="商户">{{ merchant?.merchantName }}</el-form-item>
        <el-form-item label="当前费率">
          <span class="mono">{{ formatBasisPoints(merchant?.feeRateBp) }}</span>
        </el-form-item>
        <el-form-item label="新费率（%）" required>
          <el-input v-model="feeInput">
            <template #suffix>%</template>
          </el-input>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="feeVisible = false">取消</el-button>
        <el-button type="primary" :loading="feeSaving" @click="submitFee">保存</el-button>
      </template>
    </el-dialog>

    <!-- 绑定 AppID -->
    <el-dialog v-model="bindVisible" title="绑定子商户 AppID" width="460px" :close-on-click-modal="false">
      <el-form label-width="110px">
        <el-form-item label="AppID" required>
          <el-input v-model="bindInput" placeholder="wx 开头的 18 位 AppID" />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="AppID 必须与小程序/公众号一致，否则支付会报 appid 与 openid 不匹配。"
      />
      <template #footer>
        <el-button @click="bindVisible = false">取消</el-button>
        <el-button type="primary" :loading="binding" @click="submitBind">绑定</el-button>
      </template>
    </el-dialog>

    <!-- 停用商户 -->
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

    <!-- 上传证书 -->
    <el-dialog v-model="certVisible" title="上传商户证书" width="560px" :close-on-click-modal="false">
      <el-form ref="certFormRef" :model="certForm" :rules="certRules" label-width="110px">
        <el-form-item label="证书序列号" prop="serialNo">
          <el-input v-model="certForm.serialNo" placeholder="从商户平台下载的证书序列号" />
        </el-form-item>
        <el-form-item label="私钥 PEM" prop="privateKeyPem">
          <el-input
            v-model="certForm.privateKeyPem"
            type="textarea"
            :rows="6"
            placeholder="-----BEGIN PRIVATE KEY----- ..."
          />
        </el-form-item>
        <el-form-item label="生效时间" prop="notBefore">
          <el-date-picker v-model="certForm.notBefore" type="datetime" style="width: 100%" />
        </el-form-item>
        <el-form-item label="到期时间" prop="notAfter">
          <el-date-picker v-model="certForm.notAfter" type="datetime" style="width: 100%" />
        </el-form-item>
      </el-form>
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="私钥只经 HTTPS 传给后端并由 KMS 加密存储，前端不做任何持久化。"
      />
      <template #footer>
        <el-button @click="certVisible = false">取消</el-button>
        <el-button type="primary" :loading="certSaving" @click="submitCert">上传</el-button>
      </template>
    </el-dialog>

    <!-- 吊销证书 -->
    <el-dialog v-model="revokeVisible" title="吊销证书" width="440px" :close-on-click-modal="false">
      <el-alert type="error" :closable="false" show-icon title="吊销后该证书立即失效，需尽快上传新证书。" style="margin-bottom: 14px" />
      <el-form label-width="84px">
        <el-form-item label="吊销原因" required>
          <el-input v-model="revokeReason" type="textarea" :rows="3" maxlength="120" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="revokeVisible = false">取消</el-button>
        <el-button type="danger" :loading="revoking" @click="submitRevoke">确认吊销</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import {
  bindSubAppId,
  createMerchantCert,
  disableMerchant,
  enableMerchant,
  getMerchant,
  listMerchantCerts,
  listPlatformCerts,
  patchMerchant,
  revokeCert,
  rotateCert,
} from '@/api/merchants'
import { ApiError } from '@/api/http'
import type { MerchantCert, MerchantDetail, PlatformCert } from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'
import { daysUntil, formatDateTime } from '@/utils/datetime'
import { formatBasisPoints } from '@/utils/format'

const route = useRoute()
const merchantId = computed(() => String(route.params.id ?? ''))

const merchant = ref<MerchantDetail | null>(null)
const certs = ref<MerchantCert[]>([])
const platformCerts = ref<PlatformCert[]>([])
const loading = ref(false)
const certLoading = ref(false)
const errorMessage = ref('')

function expiringSoon(notAfter: string): boolean {
  const days = daysUntil(notAfter)
  return days !== null && days <= 45
}

async function loadMerchant(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    merchant.value = await getMerchant(merchantId.value)
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载商户失败'
  } finally {
    loading.value = false
  }
}

async function loadCerts(): Promise<void> {
  certLoading.value = true
  try {
    certs.value = await listMerchantCerts(merchantId.value)
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '加载证书失败')
  } finally {
    certLoading.value = false
  }
}

async function loadPlatformCerts(): Promise<void> {
  try {
    platformCerts.value = await listPlatformCerts()
  } catch {
    platformCerts.value = []
  }
}

/* ---- 改费率 ---- */
const feeVisible = ref(false)
const feeSaving = ref(false)
const feeInput = ref('')

function openFee(): void {
  feeInput.value = ((merchant.value?.feeRateBp ?? 0) / 100).toFixed(2)
  feeVisible.value = true
}

async function submitFee(): Promise<void> {
  const percent = Number(feeInput.value)
  if (!Number.isFinite(percent) || percent < 0 || percent > 100) {
    ElMessage.warning('费率应在 0~100 之间')
    return
  }
  feeSaving.value = true
  try {
    await patchMerchant(merchantId.value, { feeRateBp: Math.round(percent * 100) })
    ElMessage.success('费率已更新')
    feeVisible.value = false
    await loadMerchant()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '更新费率失败')
  } finally {
    feeSaving.value = false
  }
}

/* ---- 启停用 ---- */
async function onEnable(): Promise<void> {
  try {
    await enableMerchant(merchantId.value)
    ElMessage.success('商户已启用')
    await loadMerchant()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '启用失败')
  }
}

const disableVisible = ref(false)
const disabling = ref(false)
const disableReason = ref('')

function openDisable(): void {
  disableReason.value = ''
  disableVisible.value = true
}

async function submitDisable(): Promise<void> {
  if (disableReason.value.trim() === '') {
    ElMessage.warning('请填写停用原因')
    return
  }
  disabling.value = true
  try {
    await disableMerchant(merchantId.value, disableReason.value.trim())
    ElMessage.success('商户已停用')
    disableVisible.value = false
    await loadMerchant()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '停用失败')
  } finally {
    disabling.value = false
  }
}

/* ---- 绑定 AppID ---- */
const bindVisible = ref(false)
const binding = ref(false)
const bindInput = ref('')

function openBindSubAppId(): void {
  bindInput.value = merchant.value?.subAppId ?? ''
  bindVisible.value = true
}

async function submitBind(): Promise<void> {
  if (!/^wx[0-9a-f]{16}$/i.test(bindInput.value.trim())) {
    ElMessage.warning('AppID 格式不正确（wx + 16 位十六进制）')
    return
  }
  binding.value = true
  try {
    await bindSubAppId(merchantId.value, bindInput.value.trim())
    ElMessage.success('AppID 已绑定')
    bindVisible.value = false
    await loadMerchant()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '绑定失败')
  } finally {
    binding.value = false
  }
}

/* ---- 证书 ---- */
const certVisible = ref(false)
const certSaving = ref(false)
const certFormRef = ref<FormInstance>()
const certForm = reactive({
  serialNo: '',
  privateKeyPem: '',
  notBefore: new Date(),
  notAfter: new Date(Date.now() + 365 * 86400000),
})

const certRules: FormRules<typeof certForm> = {
  serialNo: [{ required: true, message: '请输入证书序列号', trigger: 'blur' }],
  privateKeyPem: [
    { required: true, message: '请粘贴私钥 PEM', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (!value.includes('PRIVATE KEY')) callback(new Error('看起来不是有效的 PEM 私钥'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  notBefore: [{ required: true, message: '请选择生效时间', trigger: 'change' }],
  notAfter: [{ required: true, message: '请选择到期时间', trigger: 'change' }],
}

function openCertDialog(): void {
  certForm.serialNo = ''
  certForm.privateKeyPem = ''
  certForm.notBefore = new Date()
  certForm.notAfter = new Date(Date.now() + 365 * 86400000)
  certVisible.value = true
}

async function submitCert(): Promise<void> {
  const valid = await certFormRef.value?.validate().catch(() => false)
  if (!valid) return
  certSaving.value = true
  try {
    await createMerchantCert(merchantId.value, {
      serialNo: certForm.serialNo.trim(),
      privateKeyPem: certForm.privateKeyPem,
      notBefore: new Date(certForm.notBefore).toISOString(),
      notAfter: new Date(certForm.notAfter).toISOString(),
    })
    ElMessage.success('证书已上传')
    certVisible.value = false
    await loadCerts()
    await loadMerchant()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '上传证书失败')
  } finally {
    certSaving.value = false
  }
}

async function onRotate(row: MerchantCert): Promise<void> {
  try {
    await rotateCert(row.id)
    ElMessage.success('证书已轮换')
    await loadCerts()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '轮换失败')
  }
}

const revokeVisible = ref(false)
const revoking = ref(false)
const revokeReason = ref('')
const revokeTarget = ref<MerchantCert | null>(null)

function openRevoke(row: MerchantCert): void {
  revokeTarget.value = row
  revokeReason.value = ''
  revokeVisible.value = true
}

async function submitRevoke(): Promise<void> {
  if (!revokeTarget.value) return
  if (revokeReason.value.trim() === '') {
    ElMessage.warning('请填写吊销原因')
    return
  }
  revoking.value = true
  try {
    await revokeCert(revokeTarget.value.id, revokeReason.value.trim())
    ElMessage.success('证书已吊销')
    revokeVisible.value = false
    await loadCerts()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '吊销失败')
  } finally {
    revoking.value = false
  }
}

onMounted(async () => {
  await loadMerchant()
  await Promise.all([loadCerts(), loadPlatformCerts()])
})
</script>

<style scoped>
.stat-row {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
  margin-top: 16px;
}

.stat {
  background: #f8fafc;
  border-radius: 8px;
  padding: 12px 14px;
}

.stat__label {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
  margin-bottom: 4px;
}

.stat__value {
  font-family: var(--wxmc-mono);
  font-size: 18px;
  font-weight: 600;
}

.subappid-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.toolbar {
  margin-bottom: 4px;
}
</style>
