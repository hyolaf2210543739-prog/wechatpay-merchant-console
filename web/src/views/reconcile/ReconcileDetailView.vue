<template>
  <div class="page">
    <PageHeader
      :title="batch ? `差异工作台 · ${batch.billDate}` : '差异工作台'"
      :description="batch ? `${nameOf(batch.merchantId)} · ${labelOf('billType', batch.billType)} · 批次 #${batch.id}` : ''"
      back
    >
      <template #badge>
        <StatusTag v-if="batch" kind="batchStatus" :status="batch.status" />
      </template>
      <template #actions>
        <el-button v-permission="'reconcile:read'" :disabled="!batch" :loading="downloading" @click="onDownload">
          <AppIcon name="download" :size="15" style="margin-right: 5px" />下载对账报告
        </el-button>
        <el-button :loading="loading" @click="reload">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />
    <el-alert
      v-if="batch?.failureReason"
      :title="`账单处理失败：${batch.failureReason}`"
      type="error"
      show-icon
      :closable="false"
    />
    <el-skeleton v-if="loading && !batch" :rows="6" animated />

    <template v-if="batch">
      <section class="summary-row">
        <MetricCard title="账单笔数" icon="order" tone="info" :value="formatCount(batch.totalCount)" />
        <MetricCard title="账单金额" icon="wallet" tone="primary">
          <AmountText :cents="batch.totalAmountCents" />
        </MetricCard>
        <MetricCard title="差异总数" icon="reconcile" tone="warning" :value="`${batch.diffTotal} 条`" />
        <MetricCard
          title="待处理"
          icon="clock"
          :tone="batch.diffOpen > 0 ? 'danger' : 'success'"
          :value="`${batch.diffOpen} 条`"
        />
        <MetricCard
          title="资损风险"
          icon="warning"
          :tone="batch.assetLossRiskCount > 0 ? 'danger' : 'success'"
          :value="`${batch.assetLossRiskCount} 条`"
          :hint="batch.assetLossRiskCount > 0 ? '非零即告警' : '无资损风险差异'"
        />
      </section>

      <!-- D01~D07 分组统计（按当前筛选结果统计） -->
      <section class="card">
        <div class="card__title">
          差异分组统计（D01~D07）
          <small>点击卡片筛选对应差异码；数字为后端返回的全部差异</small>
        </div>
        <div class="diff-groups">
          <button
            v-for="group in diffGroups"
            :key="group.diffCode"
            type="button"
            class="diff-group"
            :class="{
              'diff-group--active': filters.code === group.diffCode,
              'diff-group--risk': group.assetLossRisk && group.count > 0,
            }"
            @click="toggleCode(group.diffCode)"
          >
            <div class="diff-group__head">
              <StatusTag kind="diffCode" :status="group.diffCode" />
              <span v-if="group.assetLossRisk" class="diff-group__risk">资损</span>
            </div>
            <div class="diff-group__count">{{ group.count }}</div>
            <div class="diff-group__meaning">{{ group.meaning }}</div>
          </button>
        </div>
      </section>

      <section class="card card--flush">
        <div class="list-toolbar">
          <div class="list-toolbar__left">
            <el-select v-model="filters.code" placeholder="全部差异码" clearable style="width: 170px" size="small" @change="loadDiffs">
              <el-option v-for="item in DIFF_CODE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
            <el-checkbox v-model="filters.onlyOpen" size="small" @change="loadDiffs">只看待处理</el-checkbox>
          </div>
          <div class="text-secondary" style="font-size: 12px">
            共 {{ diffs.length }} 条 · 仅「待处理」条目可操作
          </div>
        </div>

        <el-table v-loading="loading" :data="diffs" row-key="id" stripe style="width: 100%" size="small">
          <el-table-column label="差异码" width="140">
            <template #default="{ row }">
              <StatusTag kind="diffCode" :status="row.diffCode" />
            </template>
          </el-table-column>
          <el-table-column prop="diffCodeLabel" label="差异类型" width="110" />
          <el-table-column label="商户订单号" width="180">
            <template #default="{ row }">
              <span class="mono">{{ row.outTradeNo ?? '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="本地金额" width="120" align="right" class-name="num-cell">
            <template #default="{ row }"><AmountText :cents="row.localAmountCents" /></template>
          </el-table-column>
          <el-table-column label="渠道金额" width="120" align="right" class-name="num-cell">
            <template #default="{ row }"><AmountText :cents="row.channelAmountCents" /></template>
          </el-table-column>
          <el-table-column label="差额" width="110" align="right" class-name="num-cell">
            <template #default="{ row }">
              <span :class="{ 'text-danger': !!row.amountGapCents }">
                <AmountText :cents="row.amountGapCents" />
              </span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="100">
            <template #default="{ row }"><StatusTag kind="diffStatus" :status="row.status" /></template>
          </el-table-column>
          <el-table-column label="资损" width="80">
            <template #default="{ row }">
              <el-tag v-if="row.assetLossRisk" size="small" type="danger" effect="plain">有</el-tag>
              <span v-else class="text-secondary">无</span>
            </template>
          </el-table-column>
          <el-table-column prop="detail" label="详情" min-width="220" show-overflow-tooltip />
          <el-table-column label="处理人" width="130">
            <template #default="{ row }">
              <span class="text-secondary">{{ row.handledBy ?? '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="90" fixed="right">
            <template #default="{ row }">
              <el-button
                v-permission="'reconcile:handle'"
                link
                type="primary"
                size="small"
                :disabled="row.status !== 'OPEN'"
                @click="openHandle(row)"
              >
                处理
              </el-button>
            </template>
          </el-table-column>
          <template #empty>
            <EmptyState description="该筛选条件下没有差异记录" />
          </template>
        </el-table>
      </section>

      <section class="card">
        <div class="card__title">账单文件留存</div>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="SHA256">
            <span class="mono">{{ batch.fileHash ?? '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="文件名">{{ batch.fileName ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="存储路径">
            <span class="mono text-secondary">{{ batch.storagePath ?? '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="批次生成时间">{{ formatDateTime(batch.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="比对完成时间">{{ formatDateTime(batch.finishedAt) }}</el-descriptions-item>
          <el-descriptions-item label="账单类型">{{ labelOf('billType', batch.billType) }}</el-descriptions-item>
        </el-descriptions>
        <p class="text-secondary fingerprint-hint">
          原账单文件按 SHA256 留存，可用于事后复比对；报告中的每一行都能回溯到该文件。
        </p>
      </section>
    </template>

    <DiffHandleDialog v-model="handleVisible" :diff="handleTarget" @handled="onHandled" />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import MetricCard from '@/components/MetricCard.vue'
import AmountText from '@/components/AmountText.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import DiffHandleDialog from './DiffHandleDialog.vue'
import { useMerchantOptions } from '@/composables/useMerchantOptions'
import { downloadReport, getBatch, listDiffs } from '@/api/reconcile'
import { ApiError } from '@/api/http'
import type { BatchDetailView, DiffCode, ReconcileDiffView } from '@/api/types'
import { DIFF_CODE_OPTIONS, DIFF_CODE_RULES, labelOf } from '@/utils/dict'
import { formatCount } from '@/utils/format'
import { formatDateTime } from '@/utils/datetime'
import { saveBlob } from '@/utils/download'

const route = useRoute()
const batchId = computed(() => Number(route.params.batchId ?? 0))
const { ensureLoaded, nameOf } = useMerchantOptions()

const batch = ref<BatchDetailView | null>(null)
const diffs = ref<ReconcileDiffView[]>([])
const loading = ref(false)
const downloading = ref(false)
const errorMessage = ref('')

const filters = reactive<{ code: DiffCode | ''; onlyOpen: boolean }>({ code: '', onlyOpen: true })

/**
 * 分组统计：后端只给 diffTotal / diffOpen / assetLossRiskCount，
 * 按差异码的细分数量由前端在拉全量差异时统计。
 */
const codeCounts = ref<Record<string, number>>({})

const diffGroups = computed(() =>
  (Object.keys(DIFF_CODE_RULES) as DiffCode[]).map((code) => ({
    diffCode: code,
    meaning: DIFF_CODE_RULES[code]?.meaning ?? '',
    assetLossRisk: DIFF_CODE_RULES[code]?.assetLossRisk ?? false,
    count: codeCounts.value[code] ?? 0,
  })),
)

function toggleCode(code: DiffCode): void {
  filters.code = filters.code === code ? '' : code
  void loadDiffs()
}

async function loadBatch(): Promise<void> {
  try {
    batch.value = await getBatch(batchId.value)
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载批次失败'
  }
}

async function loadDiffs(): Promise<void> {
  loading.value = true
  try {
    diffs.value = await listDiffs(batchId.value, { code: filters.code, onlyOpen: filters.onlyOpen })
    // 只有在未按差异码筛选时，才把当前结果当作全量统计
    if (filters.code === '' && !filters.onlyOpen) {
      const counts: Record<string, number> = {}
      diffs.value.forEach((diff) => {
        counts[diff.diffCode] = (counts[diff.diffCode] ?? 0) + 1
      })
      codeCounts.value = counts
    }
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '加载差异失败')
    diffs.value = []
  } finally {
    loading.value = false
  }
}

/** 分组统计需要全量差异，单独再拉一次（不影响当前筛选视图） */
async function loadAllDiffsForStats(): Promise<void> {
  try {
    const all = await listDiffs(batchId.value, { onlyOpen: false })
    const counts: Record<string, number> = {}
    all.forEach((diff) => {
      counts[diff.diffCode] = (counts[diff.diffCode] ?? 0) + 1
    })
    codeCounts.value = counts
  } catch {
    codeCounts.value = {}
  }
}

async function reload(): Promise<void> {
  await Promise.all([loadBatch(), loadDiffs(), loadAllDiffsForStats()])
}

/* ---- 处理差异 ---- */
const handleVisible = ref(false)
const handleTarget = ref<ReconcileDiffView | null>(null)

function openHandle(diff: ReconcileDiffView): void {
  handleTarget.value = diff
  handleVisible.value = true
}

async function onHandled(): Promise<void> {
  await reload()
}

/* ---- 报告下载 ---- */
async function onDownload(): Promise<void> {
  downloading.value = true
  try {
    const { blob, filename } = await downloadReport(batchId.value)
    saveBlob(blob, filename ?? `recon-${batchId.value}.csv`)
    ElMessage.success('报告已开始下载')
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '下载失败')
  } finally {
    downloading.value = false
  }
}

onMounted(async () => {
  await ensureLoaded()
  await reload()
})
</script>

<style scoped>
.summary-row {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 14px;
}

.diff-groups {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
  gap: 10px;
}

.diff-group {
  text-align: left;
  border: 1px solid var(--wxmc-border);
  border-radius: 10px;
  background: #fff;
  padding: 10px 12px;
  cursor: pointer;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
  font: inherit;
}

.diff-group:hover {
  border-color: var(--el-color-primary);
}

.diff-group--active {
  border-color: var(--el-color-primary);
  box-shadow: 0 0 0 2px rgba(7, 193, 96, 0.12);
}

.diff-group--risk {
  background: #fff8f8;
}

.diff-group__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
}

.diff-group__risk {
  font-size: 11px;
  color: var(--wxmc-danger);
}

.diff-group__count {
  font-family: var(--wxmc-mono);
  font-size: 20px;
  font-weight: 600;
  margin: 6px 0 2px;
}

.diff-group__meaning {
  font-size: 11px;
  color: var(--wxmc-text-secondary);
  line-height: 1.5;
}

.list-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--wxmc-border);
  flex-wrap: wrap;
}

.list-toolbar__left {
  display: flex;
  gap: 14px;
  align-items: center;
}

.fingerprint-hint {
  margin: 10px 0 0;
  font-size: 12px;
}

@media (max-width: 1400px) {
  .diff-groups {
    grid-template-columns: repeat(4, minmax(0, 1fr));
  }
}

@media (max-width: 1200px) {
  .summary-row {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
</style>
