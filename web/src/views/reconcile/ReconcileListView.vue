<template>
  <div class="page">
    <PageHeader title="对账中心" description="T+1 下载渠道账单（校验 SHA256）、三方比对、差异标注与人工处理留痕。">
      <template #actions>
        <el-button v-permission="'reconcile:handle'" type="primary" :loading="running" @click="onRun">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />触发对账
        </el-button>
        <el-button :loading="loading" @click="load">
          <AppIcon name="search" :size="15" style="margin-right: 5px" />查询
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <el-alert
      v-if="runResult"
      :type="runResult.failures.length > 0 ? 'warning' : 'success'"
      show-icon
      :closable="true"
      class="run-result"
      @close="runResult = null"
    >
      <template #title>
        对账任务完成：创建 {{ runResult.batchesCreated }} 个批次，成功 {{ runResult.batchesSucceeded }}，失败
        {{ runResult.batchesFailed }}，差异 {{ runResult.diffCount }} 条（其中资损风险
        {{ runResult.assetLossRiskCount }} 条）
      </template>
      <div v-if="runResult.failures.length > 0" class="run-result__failures">
        <div v-for="(failure, index) in runResult.failures" :key="index">{{ failure }}</div>
      </div>
    </el-alert>

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="load">
        <el-form-item label="账单日期（必填）">
          <el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD" style="width: 170px" />
        </el-form-item>
        <el-form-item label=" ">
          <el-button type="primary" @click="load">查询该日批次</el-button>
        </el-form-item>
      </el-form>
      <p class="hint text-secondary">
        对账流程：下载账单（校验 SHA256）→ 与本地订单逐笔比对 → 生成 D01~D07 差异 → 人工处理并留痕。
        任何修正都以补录/冲正实现，绝不直接改原始记录。
      </p>
    </section>

    <section class="summary-row">
      <MetricCard title="批次总数" icon="reconcile" tone="primary" :value="`${batches.length} 个`" />
      <MetricCard title="存在差异" icon="warning" tone="danger" :value="`${diffBatchCount} 个`" />
      <MetricCard title="账单总笔数" icon="order" tone="info" :value="formatCount(totalCount)" />
      <MetricCard title="账单总金额" icon="wallet" tone="success">
        <AmountText :cents="totalAmountCents" />
      </MetricCard>
    </section>

    <section class="card card--flush">
      <el-table v-loading="loading" :data="batches" row-key="id" stripe style="width: 100%">
        <el-table-column label="商户" min-width="190">
          <template #default="{ row }">
            <span class="text-ellipsis" :title="nameOf(row.merchantId)">{{ nameOf(row.merchantId) }}</span>
            <span class="text-secondary mono" style="font-size: 12px"> #{{ row.merchantId }}</span>
          </template>
        </el-table-column>
        <el-table-column label="账单类型" width="110">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="dictOf('billType', row.billType).effect">
              {{ labelOf('billType', row.billType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="billDate" label="账单日期" width="120" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }"><StatusTag kind="batchStatus" :status="row.status" /></template>
        </el-table-column>
        <el-table-column label="账单笔数" width="110" align="right" class-name="num-cell">
          <template #default="{ row }">{{ formatCount(row.totalCount) }}</template>
        </el-table-column>
        <el-table-column label="账单金额" width="140" align="right" class-name="num-cell">
          <template #default="{ row }"><AmountText :cents="row.totalAmountCents" /></template>
        </el-table-column>
        <el-table-column label="文件指纹" min-width="190">
          <template #default="{ row }">
            <el-tooltip v-if="row.fileHash" :content="`SHA256：${row.fileHash}`" placement="top">
              <span class="mono text-secondary">{{ row.fileHash.slice(0, 16) }}…</span>
            </el-tooltip>
            <span v-else class="text-secondary">—</span>
          </template>
        </el-table-column>
        <el-table-column label="失败原因" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">
            <span :class="row.failureReason ? 'text-danger' : 'text-secondary'">
              {{ row.failureReason ?? '—' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="生成时间" width="170">
          <template #default="{ row }">
            <span class="text-secondary">{{ formatDateTime(row.createdAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="goDetail(row.id)">差异工作台</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="该日期还没有对账批次，可点击右上角「触发对账」" />
        </template>
      </el-table>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import MetricCard from '@/components/MetricCard.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { listBatches, runReconcile } from '@/api/reconcile'
import { ApiError } from '@/api/http'
import type { BatchView, ReconcileRunResult } from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'
import { formatCount } from '@/utils/format'
import { formatDateTime, todayString } from '@/utils/datetime'

const router = useRouter()
const { ensureLoaded, nameOf } = useMerchantOptions()

const date = ref(todayString())
const loading = ref(false)
const running = ref(false)
const errorMessage = ref('')
const batches = ref<BatchView[]>([])
const runResult = ref<ReconcileRunResult | null>(null)

const diffBatchCount = computed(() => batches.value.filter((batch) => batch.status === 'DIFF').length)
const totalCount = computed(() => batches.value.reduce((sum, batch) => sum + batch.totalCount, 0))
const totalAmountCents = computed(() => batches.value.reduce((sum, batch) => sum + batch.totalAmountCents, 0))

async function load(): Promise<void> {
  if (!date.value) {
    ElMessage.warning('请选择账单日期')
    return
  }
  loading.value = true
  errorMessage.value = ''
  try {
    batches.value = await listBatches(date.value)
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载对账批次失败'
    batches.value = []
  } finally {
    loading.value = false
  }
}

async function onRun(): Promise<void> {
  if (!date.value) {
    ElMessage.warning('请选择账单日期')
    return
  }
  running.value = true
  try {
    runResult.value = await runReconcile(date.value)
    ElMessage.success(
      `已触发对账：创建 ${runResult.value.batchesCreated} 个批次，差异 ${runResult.value.diffCount} 条`,
    )
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '触发对账失败')
  } finally {
    running.value = false
  }
}

function goDetail(id: number): void {
  void router.push({ name: 'reconcile-detail', params: { batchId: String(id) } })
}

onMounted(async () => {
  await ensureLoaded()
  await load()
})
</script>

<style scoped>
.summary-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}

.hint {
  margin: 10px 0 0;
  font-size: 12px;
  line-height: 1.7;
}

.run-result {
  margin-bottom: 4px;
}

.run-result__failures {
  margin-top: 6px;
  font-size: 12px;
}

@media (max-width: 1100px) {
  .summary-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
