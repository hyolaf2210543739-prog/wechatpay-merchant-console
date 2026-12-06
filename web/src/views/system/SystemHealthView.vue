<template>
  <div class="page">
    <PageHeader title="系统状态" description="依赖健康、队列积压、卡单与证书告警；异常项会进监控大盘。">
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
        <MetricCard title="服务版本" icon="system" tone="primary" :value="`v${health.version}`" :hint="`已运行 ${formatDuration(health.uptimeSeconds)}`" />
        <MetricCard title="数据库" icon="wallet" tone="success" :hint="`延迟 ${health.db.latencyMs ?? '—'} ms`">
          <StatusTag kind="healthStatus" :status="health.db.status" />
        </MetricCard>
        <MetricCard title="Redis" icon="system" tone="info">
          <StatusTag kind="healthStatus" :status="health.redis.status" />
        </MetricCard>
        <MetricCard
          title="队列积压"
          icon="clock"
          :tone="health.queueBacklog > 100 ? 'danger' : 'warning'"
          :value="formatCount(health.queueBacklog)"
          hint="回调/对账任务待处理条数"
        />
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
      </section>

      <section class="card">
        <div class="card__title">审计哈希链</div>
        <div class="chain-status">
          <StatusTag kind="healthStatus" :status="health.auditChainValid ? 'UP' : 'DOWN'" />
          <span>{{ health.auditChainValid ? '哈希链完整，未发现篡改' : '哈希链异常，请立即排查' }}</span>
          <el-button link type="primary" @click="router.push('/audit')">去审计日志校验</el-button>
        </div>
      </section>

      <section class="card">
        <div class="card__title">
          证书到期提醒
          <small>{{ health.certAlerts.length }} 条</small>
        </div>
        <el-table :data="health.certAlerts" size="small">
          <el-table-column prop="merchantName" label="商户" min-width="200" show-overflow-tooltip />
          <el-table-column prop="serialNo" label="证书序列号" min-width="240">
            <template #default="{ row }"><span class="mono">{{ row.serialNo }}</span></template>
          </el-table-column>
          <el-table-column label="到期时间" width="180">
            <template #default="{ row }">{{ formatDateTime(row.notAfter) }}</template>
          </el-table-column>
          <el-table-column label="剩余天数" width="120" align="right" class-name="num-cell">
            <template #default="{ row }">
              <span :class="row.daysLeft <= 0 ? 'text-danger' : 'text-warning'">
                {{ row.daysLeft <= 0 ? '已过期' : `${row.daysLeft} 天` }}
              </span>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="所有证书都在有效期内" />
          </template>
        </el-table>
      </section>

      <section class="card">
        <div class="card__title">
          系统配置
          <small>敏感项由后端脱敏返回，前端不做任何解密</small>
        </div>
        <el-table :data="config" size="small">
          <el-table-column prop="key" label="配置项" min-width="260">
            <template #default="{ row }"><span class="mono">{{ row.key }}</span></template>
          </el-table-column>
          <el-table-column prop="value" label="当前值" width="220">
            <template #default="{ row }">
              <span class="mono">{{ row.secret ? '******' : row.value }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="description" label="说明" min-width="260" show-overflow-tooltip />
          <el-table-column label="更新时间" width="170">
            <template #default="{ row }">
              <span class="text-secondary">{{ formatDateTime(row.updatedAt) }}</span>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="暂无配置项" />
          </template>
        </el-table>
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
import { fetchHealth, fetchSystemConfig } from '@/api/system'
import { ApiError } from '@/api/http'
import type { SystemConfig, SystemHealth } from '@/api/types'
import { formatDateTime, formatDuration } from '@/utils/datetime'
import { formatCount } from '@/utils/format'

const router = useRouter()
const health = ref<SystemHealth | null>(null)
const config = ref<SystemConfig>([])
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

onMounted(load)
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
}

@media (max-width: 1400px) {
  .health-row {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
