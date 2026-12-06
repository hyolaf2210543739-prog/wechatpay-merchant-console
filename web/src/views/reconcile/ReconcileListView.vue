<template>
  <div class="page">
    <PageHeader title="对账中心" description="T+1 下载渠道账单、三方比对、差异标注与人工处理留痕。">
      <template #actions>
        <el-button v-permission="'reconcile:run'" type="primary" :loading="running" @click="onRun">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />触发对账
        </el-button>
        <el-button :loading="loading" @click="load">
          <AppIcon name="search" :size="15" style="margin-right: 5px" />查询
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="load">
        <el-form-item label="账单日期">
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
      <MetricCard title="差异批次" icon="warning" tone="danger" :value="`${diffBatchCount} 个`" />
      <MetricCard title="账单总笔数" icon="order" tone="info" :value="formatCount(totalCount)" />
      <MetricCard title="账单总金额" icon="wallet" tone="success">
        <AmountText :cents="totalAmountCents" />
      </MetricCard>
    </section>

    <section class="card card--flush">
      <el-table v-loading="loading" :data="batches" row-key="id" stripe style="width: 100%">
        <el-table-column prop="merchantName" label="商户" min-width="180" show-overflow-tooltip />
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
        <el-table-column label="文件指纹" min-width="200">
          <template #default="{ row }">
            <el-tooltip :content="`SHA256：${row.fileHash}`" placement="top">
              <span class="mono text-secondary">{{ row.fileHash.slice(0, 16) }}…</span>
            </el-tooltip>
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
import { listBatches, runReconcile } from '@/api/reconcile'
import { ApiError } from '@/api/http'
import type { ReconcileBatch } from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'
import { formatCount } from '@/utils/format'
import { formatDateTime, todayString } from '@/utils/datetime'

const router = useRouter()

const date = ref(todayString())
const loading = ref(false)
const running = ref(false)
const errorMessage = ref('')
const batches = ref<ReconcileBatch[]>([])

const diffBatchCount = computed(() => batches.value.filter((batch) => batch.status === 'DIFF').length)
const totalCount = computed(() => batches.value.reduce((sum, batch) => sum + batch.totalCount, 0))
const totalAmountCents = computed(() => batches.value.reduce((sum, batch) => sum + batch.totalAmountCents, 0))

async function load(): Promise<void> {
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
  running.value = true
  try {
    const result = await runReconcile(date.value)
    ElMessage.success(`已提交对账任务 ${result.taskId}，稍后刷新查看结果`)
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '触发对账失败')
  } finally {
    running.value = false
  }
}

function goDetail(id: string): void {
  void router.push({ name: 'reconcile-detail', params: { batchId: id } })
}

onMounted(load)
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

@media (max-width: 1100px) {
  .summary-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
