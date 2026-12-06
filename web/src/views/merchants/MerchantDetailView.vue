<template>
  <div class="page">
    <PageHeader
      :title="merchant ? merchant.merchantName : '商户详情'"
      :description="merchant ? `商户号 ${merchant.merchantNo} · ID ${merchant.id}` : ''"
      back
    >
      <template #badge>
        <StatusTag v-if="merchant" kind="merchantStatus" :status="merchant.status" />
      </template>
      <template #actions>
        <el-button
          v-if="merchant?.status === 'ACTIVE'"
          v-permission="'merchant:manage'"
          type="danger"
          plain
          @click="openDisable"
        >
          停用商户
        </el-button>
        <el-button v-else v-permission="'merchant:manage'" type="success" @click="onEnable">启用商户</el-button>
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
            <span class="mono">{{ merchant.feeRatePercent }}</span>
            <span class="text-secondary" style="font-size: 12px">（{{ merchant.feeRateBp }} bp）</span>
            <el-button v-permission="'merchant:manage'" link type="primary" size="small" @click="openFee">
              调整
            </el-button>
          </el-descriptions-item>
          <el-descriptions-item label="联系人">{{ merchant.contactName ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="上级商户 ID">
            <span class="mono">{{ merchant.parentMerchantId ?? '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="创建时间">{{ formatDateTime(merchant.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="最近更新">{{ formatDateTime(merchant.updatedAt) }}</el-descriptions-item>
          <el-descriptions-item v-if="merchant.disabledReason" label="停用原因" :span="3">
            {{ merchant.disabledReason }}
          </el-descriptions-item>
        </el-descriptions>
      </section>

      <!-- 子商户 AppID 绑定 -->
      <section class="card">
        <div class="card__title">
          子商户 AppID 绑定
          <small>openid 是 per-appid 的，绑定正确才能拿到同一个用户身份</small>
        </div>
        <div class="inline-row">
          <div>
            <span class="text-secondary">当前绑定：</span>
            <span v-if="merchant.subAppIdBound" class="mono">{{ merchant.subAppId }}</span>
            <el-tag v-else size="small" type="info" effect="plain">未绑定</el-tag>
          </div>
          <el-button v-permission="'merchant:manage'" type="primary" plain size="small" @click="openBindSubAppId">
            {{ merchant.subAppIdBound ? '改绑 AppID' : '绑定 AppID' }}
          </el-button>
        </div>
      </section>

      <!-- 门店（数据权限与业绩归属的最小维度） -->
      <section v-if="canReadStores" class="card">
        <div class="card__title">
          门店
          <small>门店不能删除，只能停用；停用后历史订单仍可查询与对账</small>
        </div>
        <div class="toolbar">
          <div class="toolbar__left">
            <span class="text-secondary">{{ activeStoreCount }} / {{ stores.length }} 家启用</span>
            <el-checkbox v-model="includeDisabled" size="small" @change="loadStores">显示已停用</el-checkbox>
          </div>
          <div class="toolbar__right">
            <el-button
              v-permission="'merchant:manage'"
              type="primary"
              size="small"
              @click="openCreateStore"
            >
              <AppIcon name="plus" :size="14" style="margin-right: 4px" />新建门店
            </el-button>
            <el-button size="small" :loading="storeLoading" @click="loadStores">刷新</el-button>
          </div>
        </div>

        <el-table v-loading="storeLoading" :data="stores" size="small" row-key="id" style="margin-top: 12px">
          <el-table-column label="门店编码" width="160">
            <template #default="{ row }"><span class="mono">{{ row.storeCode }}</span></template>
          </el-table-column>
          <el-table-column prop="storeName" label="门店名称" min-width="180" show-overflow-tooltip />
          <el-table-column label="状态" width="110">
            <template #default="{ row }"><StatusTag kind="storeStatus" :status="row.status" /></template>
          </el-table-column>
          <el-table-column label="版本" width="80" align="right" class-name="num-cell">
            <template #default="{ row }">{{ row.version }}</template>
          </el-table-column>
          <el-table-column label="最近更新" width="170">
            <template #default="{ row }">
              <span class="text-secondary">{{ formatDateTime(row.updatedAt) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="160" fixed="right">
            <template #default="{ row }">
              <el-button
                v-permission="'merchant:manage'"
                link
                type="primary"
                size="small"
                @click="openRenameStore(asStore(row))"
              >
                改名
              </el-button>
              <el-button
                v-if="row.status === 'ACTIVE'"
                v-permission="'merchant:manage'"
                link
                type="danger"
                size="small"
                @click="openDisableStore(asStore(row))"
              >
                停用
              </el-button>
              <el-button
                v-else
                v-permission="'merchant:manage'"
                link
                type="success"
                size="small"
                @click="onEnableStore(asStore(row))"
              >
                启用
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="该商户还没有门店，新建后订单才能归属到门店维度" />
          </template>
        </el-table>
        <p class="text-secondary store-hint">
          门店编码创建后不可修改：它是小程序多门店切换与对账单按门店筛选的业务标识。
        </p>
      </section>

      <!-- 商户密钥（APIv3 / AppSecret） -->
      <section class="card">
        <div class="card__title">
          商户密钥
          <small>服务端信封加密存储，接口只回答「配没配」，永不回显明文</small>
        </div>
        <div class="secret-grid">
          <div class="secret-item">
            <div class="secret-item__head">
              <span>APIv3 密钥</span>
              <el-tag v-if="secrets" :type="secrets.apiV3KeyConfigured ? 'success' : 'danger'" size="small" effect="plain">
                {{ secrets.apiV3KeyConfigured ? '已配置' : '未配置' }}
              </el-tag>
            </div>
            <p class="text-secondary secret-item__desc">回调解密与应答解密都依赖它，必须 32 个字符。</p>
            <el-button
              v-permission="'cert:manage'"
              size="small"
              type="primary"
              plain
              @click="openSecretDialog('apiV3Key')"
            >
              设置 APIv3 密钥
            </el-button>
          </div>
          <div class="secret-item">
            <div class="secret-item__head">
              <span>小程序 AppSecret</span>
              <el-tag v-if="secrets" :type="secrets.appSecretConfigured ? 'success' : 'danger'" size="small" effect="plain">
                {{ secrets.appSecretConfigured ? '已配置' : '未配置' }}
              </el-tag>
            </div>
            <p class="text-secondary secret-item__desc">jscode2session 与 access_token 需要它，必须 32 个字符。</p>
            <el-button
              v-permission="'cert:manage'"
              size="small"
              type="primary"
              plain
              @click="openSecretDialog('appSecret')"
            >
              设置 AppSecret
            </el-button>
          </div>
        </div>
      </section>

      <!-- 商户证书 -->
      <section class="card">
        <div class="card__title">
          商户 API 证书
          <small>导入新证书会把原「使用中」证书降级为「轮换并存期」，无需单独轮换</small>
        </div>
        <div class="toolbar">
          <span class="text-secondary">{{ certs.length }} 张证书</span>
          <div class="toolbar__right">
            <el-checkbox v-model="includeRetired" size="small" @change="loadCerts">显示已下线</el-checkbox>
            <el-button v-permission="'cert:manage'" type="primary" size="small" @click="openCertDialog">
              <AppIcon name="plus" :size="14" style="margin-right: 4px" />导入证书
            </el-button>
            <el-button size="small" :loading="certLoading" @click="loadCerts">刷新</el-button>
          </div>
        </div>

        <el-table v-loading="certLoading" :data="certs" size="small" style="margin-top: 12px">
          <el-table-column prop="serialNo" label="证书序列号" min-width="260">
            <template #default="{ row }"><span class="mono">{{ row.serialNo }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }"><StatusTag kind="certStatus" :status="row.status" /></template>
          </el-table-column>
          <el-table-column label="生效时间" width="170">
            <template #default="{ row }">{{ formatDateTime(row.notBefore) }}</template>
          </el-table-column>
          <el-table-column label="到期时间" width="200">
            <template #default="{ row }">
              <span>{{ formatDateTime(row.notAfter) }}</span>
              <el-tag v-if="expiringSoon(row.notAfter)" size="small" type="warning" effect="plain" style="margin-left: 6px">
                {{ daysUntil(row.notAfter) }} 天
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="下线时间" width="170">
            <template #default="{ row }">
              <span class="text-secondary">{{ formatDateTime(row.retiredAt) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="120" fixed="right">
            <template #default="{ row }">
              <el-button
                v-permission="'cert:manage'"
                link
                type="danger"
                size="small"
                :disabled="row.status === 'RETIRED'"
                @click="openRevoke(row as CertView)"
              >
                吊销
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="该商户还没有导入证书" />
          </template>
        </el-table>
      </section>

      <!-- 平台证书 -->
      <section class="card">
        <div class="card__title">
          微信平台证书
          <small>用于校验回调验签，由后端定时拉取</small>
        </div>
        <div class="toolbar">
          <span class="text-secondary">{{ platformCerts.filter((item) => item.usable).length }} / {{ platformCerts.length }} 可用</span>
          <el-button v-permission="'cert:manage'" size="small" type="primary" plain :loading="refreshing" @click="onRefreshPlatformCerts">
            <AppIcon name="refresh" :size="14" style="margin-right: 4px" />立即刷新
          </el-button>
        </div>
        <el-table :data="platformCerts" size="small" style="margin-top: 12px">
          <el-table-column prop="serialNo" label="序列号" min-width="300">
            <template #default="{ row }"><span class="mono">{{ row.serialNo }}</span></template>
          </el-table-column>
          <el-table-column label="是否可用" width="110">
            <template #default="{ row }">
              <el-tag :type="row.usable ? 'success' : 'info'" size="small" effect="plain">
                {{ row.usable ? '可用' : '已失效' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="生效时间" width="170">
            <template #default="{ row }">{{ formatDateTime(row.notBefore) }}</template>
          </el-table-column>
          <el-table-column label="到期时间" width="170">
            <template #default="{ row }">{{ formatDateTime(row.notAfter) }}</template>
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
          <span class="mono">{{ merchant?.feeRatePercent }}</span>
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

    <!-- 导入证书 -->
    <el-dialog v-model="certVisible" title="导入商户证书" width="560px" :close-on-click-modal="false">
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
        title="私钥只经 HTTPS 传给后端并立即信封加密，前端不做任何持久化。"
      />
      <template #footer>
        <el-button @click="certVisible = false">取消</el-button>
        <el-button type="primary" :loading="certSaving" @click="submitCert">导入</el-button>
      </template>
    </el-dialog>

    <!-- 吊销证书 -->
    <el-dialog v-model="revokeVisible" title="吊销证书" width="440px" :close-on-click-modal="false">
      <el-alert type="error" :closable="false" show-icon title="吊销后该证书立即失效，需尽快导入新证书。" style="margin-bottom: 14px" />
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

    <!-- 新建门店 -->
    <el-dialog v-model="storeCreateVisible" title="新建门店" width="500px" :close-on-click-modal="false">
      <el-form ref="storeFormRef" :model="storeForm" :rules="storeRules" label-width="96px">
        <el-form-item label="门店编码" prop="storeCode">
          <el-input v-model="storeForm.storeCode" placeholder="6~32 位字母、数字、下划线或中划线" />
          <div class="text-secondary" style="font-size: 12px">
            创建后不可修改，建议与线下门店编号一致，如 STORE_WJ_001
          </div>
        </el-form-item>
        <el-form-item label="门店名称" prop="storeName">
          <el-input v-model="storeForm.storeName" maxlength="64" show-word-limit placeholder="如 望京SOHO店" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="storeCreateVisible = false">取消</el-button>
        <el-button type="primary" :loading="storeSaving" @click="submitCreateStore">创建</el-button>
      </template>
    </el-dialog>

    <!-- 门店改名 -->
    <el-dialog v-model="storeRenameVisible" title="门店改名" width="460px" :close-on-click-modal="false">
      <el-form label-width="96px">
        <el-form-item label="门店编码">
          <span class="mono">{{ storeRenameTarget?.storeCode }}</span>
        </el-form-item>
        <el-form-item label="新名称" required>
          <el-input v-model="storeRenameInput" maxlength="64" show-word-limit />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="改名会让 version +1；若他人同时修改，后端返回 10005「请重试」。"
      />
      <template #footer>
        <el-button @click="storeRenameVisible = false">取消</el-button>
        <el-button type="primary" :loading="storeSaving" @click="submitRenameStore">保存</el-button>
      </template>
    </el-dialog>

    <!-- 设置密钥 -->
    <el-dialog v-model="secretVisible" :title="secretKind === 'apiV3Key' ? '设置 APIv3 密钥' : '设置 AppSecret'" width="480px" :close-on-click-modal="false">
      <el-form label-width="90px">
        <el-form-item :label="secretKind === 'apiV3Key' ? 'APIv3 密钥' : 'AppSecret'" required>
          <el-input v-model="secretInput" type="password" show-password maxlength="32" show-word-limit placeholder="32 个字符" />
        </el-form-item>
      </el-form>
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="密钥只经 HTTPS 传输并立即加密存储，接口不会回显；变更会写入审计日志。"
      />
      <template #footer>
        <el-button @click="secretVisible = false">取消</el-button>
        <el-button type="primary" :loading="secretSaving" @click="submitSecret">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import {
  bindSubAppId,
  disableMerchant,
  enableMerchant,
  getMerchant,
  getSecretsStatus,
  importMerchantCert,
  listMerchantCerts,
  listPlatformCerts,
  refreshPlatformCerts,
  revokeCert,
  setApiV3Key,
  setAppSecret,
  updateMerchant,
} from '@/api/merchants'
import { createStore, listStores, updateStore } from '@/api/stores'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { validateStoreCode, validateStoreName } from '@/utils/store'
import {
  type CertView,
  type MerchantView,
  type PlatformCertView,
  type SecretsStatus,
  type StoreView,
} from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'
import { daysUntil, formatDateTime } from '@/utils/datetime'

const route = useRoute()
const auth = useAuthStore()
const merchantId = computed(() => Number(route.params.id ?? 0))

const merchant = ref<MerchantView | null>(null)
const certs = ref<CertView[]>([])
const platformCerts = ref<PlatformCertView[]>([])
const secrets = ref<SecretsStatus | null>(null)
const loading = ref(false)
const certLoading = ref(false)
const refreshing = ref(false)
const errorMessage = ref('')
const includeRetired = ref(false)

/* ---- 门店 ---- */
/** 无 merchant:read 时整个门店区块不可见（后端也会 403） */
const canReadStores = computed(() => auth.hasPermission('merchant:read'))
const stores = ref<StoreView[]>([])
const storeLoading = ref(false)
const includeDisabled = ref(false)
const storeSaving = ref(false)
const activeStoreCount = computed(() => stores.value.filter((store) => store.status === 'ACTIVE').length)

/**
 * el-table 插槽的 row 是 Element Plus 的 `DefaultRow`（Record<PropertyKey, any>），
 * 这里集中做一次显式收窄，业务函数仍然只接受 StoreView，模板里不散落 as。
 */
function asStore(row: unknown): StoreView {
  return row as StoreView
}

async function loadStores(): Promise<void> {
  if (!canReadStores.value) return
  storeLoading.value = true
  try {
    stores.value = await listStores({
      merchantId: merchantId.value,
      includeDisabled: includeDisabled.value,
    })
  } catch (error) {
    // 数据范围外（70002）时后端直接 403，这里只提示、不阻断页面其余部分
    ElMessage.error(error instanceof ApiError ? error.message : '加载门店失败')
    stores.value = []
  } finally {
    storeLoading.value = false
  }
}

const storeCreateVisible = ref(false)
const storeFormRef = ref<FormInstance>()
const storeForm = reactive({ storeCode: '', storeName: '' })

const storeRules: FormRules<typeof storeForm> = {
  storeCode: [
    { required: true, message: '请输入门店编码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        const error = validateStoreCode(value)
        if (error) callback(new Error(error))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  storeName: [
    { required: true, message: '请输入门店名称', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        const error = validateStoreName(value)
        if (error) callback(new Error(error))
        else callback()
      },
      trigger: 'blur',
    },
  ],
}

function openCreateStore(): void {
  storeForm.storeCode = ''
  storeForm.storeName = ''
  storeCreateVisible.value = true
}

async function submitCreateStore(): Promise<void> {
  const valid = await storeFormRef.value?.validate().catch(() => false)
  if (!valid) return
  storeSaving.value = true
  try {
    await createStore({
      merchantId: merchantId.value,
      storeCode: storeForm.storeCode.trim(),
      storeName: storeForm.storeName.trim(),
    })
    ElMessage.success('门店已创建')
    storeCreateVisible.value = false
    includeDisabled.value = false
    await loadStores()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建门店失败')
  } finally {
    storeSaving.value = false
  }
}

const storeRenameVisible = ref(false)
const storeRenameInput = ref('')
const storeRenameTarget = ref<StoreView | null>(null)

function openRenameStore(store: StoreView): void {
  storeRenameTarget.value = store
  storeRenameInput.value = store.storeName
  storeRenameVisible.value = true
}

async function submitRenameStore(): Promise<void> {
  if (!storeRenameTarget.value) return
  const storeName = storeRenameInput.value.trim()
  const nameError = validateStoreName(storeName)
  if (nameError) {
    ElMessage.warning(nameError)
    return
  }
  storeSaving.value = true
  try {
    await updateStore(storeRenameTarget.value.id, { storeName })
    ElMessage.success('门店已改名')
    storeRenameVisible.value = false
    await loadStores()
  } catch (error) {
    // 并发改名会返回 10005，提示"请重试"
    ElMessage.error(error instanceof ApiError ? error.message : '改名失败，请重试')
  } finally {
    storeSaving.value = false
  }
}

/** 停用门店：二次确认，并明确告知历史订单仍可查 */
async function openDisableStore(store: StoreView): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认停用门店「${store.storeName}」？停用后该门店不能再发起新订单，但历史订单、退款与对账单仍可正常查询。`,
      '停用门店',
      { confirmButtonText: '确认停用', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await updateStore(store.id, { status: 'DISABLED' })
    ElMessage.success('门店已停用')
    await loadStores()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '停用门店失败')
  }
}

async function onEnableStore(store: StoreView): Promise<void> {
  try {
    await updateStore(store.id, { status: 'ACTIVE' })
    ElMessage.success('门店已启用')
    await loadStores()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '启用门店失败')
  }
}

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
    certs.value = await listMerchantCerts(merchantId.value, includeRetired.value)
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

async function loadSecrets(): Promise<void> {
  try {
    secrets.value = await getSecretsStatus(merchantId.value)
  } catch {
    secrets.value = null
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
    merchant.value = await updateMerchant(merchantId.value, { feeRateBp: Math.round(percent * 100) })
    ElMessage.success('费率已更新')
    feeVisible.value = false
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '更新费率失败')
  } finally {
    feeSaving.value = false
  }
}

/* ---- 启停用 ---- */
async function onEnable(): Promise<void> {
  try {
    merchant.value = await enableMerchant(merchantId.value)
    ElMessage.success('商户已启用')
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
    merchant.value = await disableMerchant(merchantId.value, disableReason.value.trim())
    ElMessage.success('商户已停用')
    disableVisible.value = false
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
  if (!/^wx[0-9a-fA-F]{16}$/.test(bindInput.value.trim())) {
    ElMessage.warning('AppID 格式不正确（wx + 16 位十六进制）')
    return
  }
  binding.value = true
  try {
    merchant.value = await bindSubAppId(merchantId.value, bindInput.value.trim())
    ElMessage.success('AppID 已绑定')
    bindVisible.value = false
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
    await importMerchantCert(merchantId.value, {
      serialNo: certForm.serialNo.trim(),
      privateKeyPem: certForm.privateKeyPem,
      notBefore: new Date(certForm.notBefore).toISOString(),
      notAfter: new Date(certForm.notAfter).toISOString(),
    })
    ElMessage.success('证书已导入（原使用中的证书已转为轮换并存期）')
    certVisible.value = false
    await loadCerts()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '导入证书失败')
  } finally {
    certSaving.value = false
  }
}

const revokeVisible = ref(false)
const revoking = ref(false)
const revokeReason = ref('')
const revokeTarget = ref<CertView | null>(null)

function openRevoke(row: CertView): void {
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

async function onRefreshPlatformCerts(): Promise<void> {
  refreshing.value = true
  try {
    const count = await refreshPlatformCerts()
    ElMessage.success(`平台证书已刷新，覆盖 ${count} 个商户`)
    await loadPlatformCerts()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '刷新平台证书失败')
  } finally {
    refreshing.value = false
  }
}

/* ---- 密钥 ---- */
const secretVisible = ref(false)
const secretSaving = ref(false)
const secretInput = ref('')
const secretKind = ref<'apiV3Key' | 'appSecret'>('apiV3Key')

function openSecretDialog(kind: 'apiV3Key' | 'appSecret'): void {
  secretKind.value = kind
  secretInput.value = ''
  secretVisible.value = true
}

async function submitSecret(): Promise<void> {
  const secret = secretInput.value.trim()
  if (secret.length !== 32) {
    ElMessage.warning('密钥必须为 32 个字符')
    return
  }
  secretSaving.value = true
  try {
    if (secretKind.value === 'apiV3Key') await setApiV3Key(merchantId.value, secret)
    else await setAppSecret(merchantId.value, secret)
    ElMessage.success('密钥已更新')
    secretVisible.value = false
    secretInput.value = ''
    await loadSecrets()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '设置密钥失败')
  } finally {
    secretSaving.value = false
  }
}

onMounted(async () => {
  await loadMerchant()
  await Promise.all([loadCerts(), loadPlatformCerts(), loadSecrets(), loadStores()])
})
</script>

<style scoped>
.inline-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.secret-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.secret-item {
  border: 1px solid var(--wxmc-border);
  border-radius: 10px;
  padding: 14px 16px;
  background: #fafbfd;
}

.secret-item__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  font-size: 13px;
  margin-bottom: 6px;
}

.secret-item__desc {
  font-size: 12px;
  margin: 0 0 10px;
  line-height: 1.6;
}

.toolbar {
  margin-bottom: 4px;
}

.toolbar__left {
  display: flex;
  align-items: center;
  gap: 14px;
}

.store-hint {
  margin: 10px 0 0;
  font-size: 12px;
}

@media (max-width: 1000px) {
  .secret-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
