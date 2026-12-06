<template>
  <div class="page">
    <PageHeader title="系统状态" description="依赖健康、卡单与证书告警、审计哈希链状态；异常项会进监控大盘。">
      <template #actions>
        <el-button :loading="loading" @click="load">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />
    <el-skeleton v-if="loading && !health" :rows="6" animated />

    <template v-if="health">
      <section class="health-row">
        <MetricCard
          title="服务版本"
          icon="system"
          tone="primary"
          :value="`v${health.version}`"
          :hint="`已运行 ${formatDuration(health.uptimeSeconds)}`"
        />
        <MetricCard title="数据库" icon="wallet" tone="success" :hint="`延迟 ${health.database.latencyMs} ms`">
          <StatusTag kind="healthStatus" :status="health.database.status" />
        </MetricCard>
        <MetricCard title="Redis" icon="system" tone="info" :hint="`延迟 ${health.redis.latencyMs} ms`">
          <StatusTag kind="healthStatus" :status="health.redis.status" />
        </MetricCard>
        <MetricCard
          title="支付中卡单"
          icon="warning"
          :tone="health.stuckOrders > 0 ? 'danger' : 'success'"
          :value="formatCount(health.stuckOrders)"
          hint="超过 30 分钟未终态"
        />
        <MetricCard
          title="待处理差异"
          icon="reconcile"
          :tone="health.openDiffs > 0 ? 'danger' : 'success'"
          :value="formatCount(health.openDiffs)"
          hint="非零即告警"
        />
        <MetricCard
          title="证书告警"
          icon="key"
          :tone="health.certAlerts.length > 0 ? 'warning' : 'success'"
          :value="`${health.certAlerts.length} 条`"
        />
      </section>

      <section class="card">
        <div class="card__title">审计哈希链</div>
        <div class="chain-status">
          <StatusTag kind="healthStatus" :status="health.auditChain.valid ? 'UP' : 'DOWN'" />
          <span>
            {{ health.auditChain.valid ? '哈希链完整，未发现篡改' : '哈希链异常，请立即排查' }}
            （已校验 {{ formatCount(health.auditChain.checkedCount) }} 条）
          </span>
          <span v-if="health.auditChain.reason" class="text-danger">{{ health.auditChain.reason }}</span>
          <el-button link type="primary" @click="router.push('/audit')">去审计日志校验</el-button>
        </div>
      </section>

      <section class="card">
        <div class="card__title">
          证书到期提醒
          <small>{{ health.certAlerts.length }} 条（level 2 = 已过期，1 = 即将到期）</small>
        </div>
        <el-table :data="health.certAlerts" size="small">
          <el-table-column label="商户" min-width="200">
            <template #default="{ row }">{{ nameOf(row.merchantId) }}</template>
          </el-table-column>
          <el-table-column label="商户 ID" width="110">
            <template #default="{ row }"><span class="mono">{{ row.merchantId }}</span></template>
          </el-table-column>
          <el-table-column prop="serialNo" label="证书序列号" min-width="260">
            <template #default="{ row }"><span class="mono">{{ row.serialNo }}</span></template>
          </el-table-column>
          <el-table-column label="到期时间" width="180">
            <template #default="{ row }">{{ formatDateTime(row.notAfter) }}</template>
          </el-table-column>
          <el-table-column label="紧急程度" width="120">
            <template #default="{ row }">
              <el-tag :type="row.level >= 2 ? 'danger' : 'warning'" size="small" effect="plain">
                {{ row.level >= 2 ? '已过期' : '即将到期' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="110">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="goMerchant(row.merchantId)">去处理</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="所有证书都在有效期内" />
          </template>
        </el-table>
      </section>

      <section class="card">
        <div class="card__title">
          系统约定
          <small>金额/时间/分页的全局口径，前后端一致</small>
        </div>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="系统版本">{{ config?.version ?? health.version }}</el-descriptions-item>
          <el-descriptions-item label="时区">{{ config?.timezone ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="币种">{{ config?.currency ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="单页上限">{{ config?.pageSizeLimit ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="约定" :span="2">
            {{ config?.conventions ?? '—' }}
          </el-descriptions-item>
        </el-descriptions>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import MetricCard from '@/components/MetricCard.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { fetchHealth, fetchSystemConfig } from '@/api/system'
import { ApiError } from '@/api/http'
import type { ConfigView, HealthView } from '@/api/types'
import { formatDateTime, formatDuration } from '@/utils/datetime'
import { formatCount } from '@/utils/format'

const router = useRouter()
const { nameOf, ensureLoaded } = useMerchantOptions()

const health = ref<HealthView | null>(null)
const config = ref<ConfigView | null>(null)
const loading = ref(false)
const errorMessage = ref('')

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const [healthData, configData] = await Promise.all([fetchHealth(), fetchSystemConfig()])
    health.value = healthData
    config.value = configData
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载系统状态失败'
  } finally {
    loading.value = false
  }
}

function goMerchant(merchantId: number): void {
  void router.push({ name: 'merchant-detail', params: { id: String(merchantId) } })
}

onMounted(async () => {
  await Promise.all([load(), ensureLoaded()])
})
</script>

<style scoped>
.health-row {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 14px;
}

.chain-status {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 13px;
  flex-wrap: wrap;
}

@media (max-width: 1400px) {
  .health-row {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
