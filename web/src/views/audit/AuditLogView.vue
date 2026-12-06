<template>
  <div class="page">
    <PageHeader title="审计日志" description="哈希链式存储：每条记录的 prevHash 指向上一条的 hash，任何篡改都会断链。">
      <template #actions>
        <el-button v-permission="'audit:verify'" type="primary" :loading="verifying" @click="onVerify">
          <AppIcon name="lock" :size="15" style="margin-right: 5px" />校验哈希链
        </el-button>
        <el-button :loading="loading" @click="reload">
          <AppIcon name="refresh" :size="15" style="margin-right: 5px" />刷新
        </el-button>
      </template>
    </PageHeader>

    <!-- 哈希链状态 -->
    <section class="card chain-card">
      <div class="chain-card__head">
        <div class="chain-card__title">哈希链状态</div>
        <div class="chain-card__result">
          <template v-if="verifyResult">
            <el-tag :type="verifyResult.valid ? 'success' : 'danger'" effect="dark">
              {{ verifyResult.valid ? '校验通过' : '校验失败' }}
            </el-tag>
            <span class="text-secondary">
              已校验 {{ formatCount(verifyResult.checkedCount) }} 条{{
                verifyResult.brokenIndex !== null ? ` · 断链位置第 ${verifyResult.brokenIndex + 1} 条` : ''
              }}
            </span>
          </template>
          <span v-else class="text-secondary">尚未校验，点击右上角「校验哈希链」</span>
        </div>
      </div>

      <el-alert
        v-if="verifyResult && !verifyResult.valid"
        :title="verifyResult.reason ?? '审计链校验未通过'"
        type="error"
        show-icon
        :closable="false"
        style="margin-bottom: 12px"
      />

      <div class="chain">
        <template v-for="(log, index) in chainPreview" :key="log.id">
          <div class="chain__node" :class="{ 'chain__node--broken': brokenNodeIds.has(String(log.id)) }">
            <div class="chain__hash mono">{{ log.hash.slice(0, 8) }}</div>
            <div class="chain__meta">{{ actionLabel(log.action) }}</div>
            <div class="chain__time">{{ formatDateTimeShort(log.createdAt) }}</div>
          </div>
          <div v-if="index < chainPreview.length - 1" class="chain__link">
            <AppIcon name="chevron-right" :size="14" />
          </div>
        </template>
      </div>
      <p class="chain__note text-secondary">
        展示最近 {{ chainPreview.length }} 条记录的 hash 链（左新右旧）。顺序校验时每条 prevHash 必须等于上一条的 hash。
      </p>
    </section>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="reload">
        <el-form-item label="操作人 ID">
          <el-input v-model="filters.actorId" placeholder="如 U0001" clearable style="width: 150px" />
        </el-form-item>
        <el-form-item label="动作">
          <el-select v-model="filters.action" placeholder="全部动作" clearable filterable style="width: 200px">
            <el-option
              v-for="item in auditActions"
              :key="item.code"
              :label="item.label"
              :value="item.code"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="资源类型">
          <el-select v-model="filters.resourceType" placeholder="全部" clearable style="width: 160px">
            <el-option v-for="type in resourceTypes" :key="type" :label="type" :value="type" />
          </el-select>
        </el-form-item>
        <el-form-item label="时间区间">
          <el-date-picker
            v-model="filters.dateRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始"
            end-placeholder="结束"
            style="width: 240px"
          />
        </el-form-item>
        <el-form-item label=" ">
          <el-button type="primary" @click="reload">查询</el-button>
          <el-button @click="reset">重置</el-button>
        </el-form-item>
      </el-form>
    </section>

    <section class="card card--flush">
      <div class="list-toolbar">
        <span>已加载 <strong>{{ count }}</strong> 条</span>
        <span class="text-secondary">
          {{ count > VIRTUAL_THRESHOLD ? '虚拟滚动已开启 · ' : '' }}{{ hasMore ? '滚动到底部加载更多' : '已加载全部' }}
        </span>
      </div>

      <VirtualTable
        :rows="rows"
        :columns="columns"
        :row-key="auditRowKey"
        :height="520"
        :loading="loading"
        :threshold="VIRTUAL_THRESHOLD"
        :row-height="46"
        @reach-bottom="loadMore"
      >
        <template #cell-createdAt="{ row }">
          <span class="text-secondary text-nowrap">{{ formatDateTime(row.createdAt) }}</span>
        </template>
        <template #cell-actor="{ row }">
          <span class="mono">{{ row.actorId }}</span>
          <el-tag size="small" effect="plain" type="info" style="margin-left: 4px">{{ row.actorType }}</el-tag>
        </template>
        <template #cell-action="{ row }">
          <span>{{ actionLabel(row.action) }}</span>
          <code class="action-code">{{ row.action }}</code>
        </template>
        <template #cell-resource="{ row }">
          <span class="mono">{{ row.resourceType }}</span>
          <span class="text-secondary"> / {{ row.resourceId }}</span>
        </template>
        <template #cell-traceId="{ row }">
          <el-tooltip :content="row.traceId" placement="top">
            <span class="mono text-secondary">{{ row.traceId.slice(0, 10) }}…</span>
          </el-tooltip>
        </template>
        <template #cell-result="{ row }">
          <StatusTag kind="auditResult" :status="row.result" />
        </template>
        <template #cell-hash="{ row }">
          <el-tooltip :content="`hash: ${row.hash}\nprevHash: ${row.prevHash}`" placement="top">
            <span class="mono chain-tag">{{ row.hash.slice(0, 10) }}</span>
          </el-tooltip>
        </template>
      </VirtualTable>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import StatusTag from '@/components/StatusTag.vue'
import VirtualTable from '@/components/VirtualTable.vue'
import { useCursorPagination } from '@/composables/useCursorPagination'
import { listAuditActions, listAuditLogs, verifyAuditChain } from '@/api/audit'
import { ApiError } from '@/api/http'
import type { AuditListQuery, AuditView, ChainView } from '@/api/types'
import type { CodeLabel } from '@/api/types'
import type { VirtualColumn } from '@/types/table'
import { dateRangeToIso, daysAgoString, formatDateTime, formatDateTimeShort, todayString } from '@/utils/datetime'
import { formatCount } from '@/utils/format'

const VIRTUAL_THRESHOLD = 200

const columns: VirtualColumn[] = [
  { key: 'createdAt', title: '时间', width: 168 },
  { key: 'actor', title: '操作人', width: 180 },
  { key: 'action', title: '动作', minWidth: 220 },
  { key: 'resource', title: '资源', minWidth: 210 },
  { key: 'result', title: '结果', width: 90 },
  { key: 'traceId', title: 'trace_id', width: 130, mono: true },
  { key: 'hash', title: 'hash', width: 130, mono: true },
]

const filters = reactive({
  actorId: '',
  action: '',
  resourceType: '',
  dateRange: null as [string, string] | null,
})

/** 动作字典来自 /audit/actions，避免前后端文案漂移 */
const auditActions = ref<CodeLabel[]>([])
const resourceTypes = ref<string[]>([])

function actionLabel(code: string): string {
  return auditActions.value.find((item) => item.code === code)?.label ?? code
}

async function loadDictionaries(): Promise<void> {
  try {
    auditActions.value = await listAuditActions()
    resourceTypes.value = Array.from(
      new Set((await listAuditLogs({ limit: 100 })).items.map((log) => log.resourceType)),
    ).sort()
  } catch {
    auditActions.value = []
  }
}

function buildQuery(): AuditListQuery {
  const range = dateRangeToIso(filters.dateRange)
  return {
    actorId: filters.actorId.trim(),
    action: filters.action.trim(),
    resourceType: filters.resourceType,
    from: range.from,
    to: range.to,
  }
}

const { items: rows, loading, hasMore, count, errorMessage, loadFirstPage, loadMore } =
  useCursorPagination<AuditView>((cursor, limit) => listAuditLogs({ ...buildQuery(), cursor, limit }))

function auditRowKey(row: AuditView): string {
  return String(row.id)
}

function reload(): void {
  void loadFirstPage()
  verifyResult.value = null
}

function reset(): void {
  filters.actorId = ''
  filters.action = ''
  filters.resourceType = ''
  filters.dateRange = null
  reload()
}

/* ---- 校验 ---- */
const verifying = ref(false)
const verifyResult = ref<ChainView | null>(null)

const chainPreview = computed(() => rows.value.slice(0, 8))

const brokenNodeIds = computed(() => {
  const result = verifyResult.value
  if (!result || result.valid || result.brokenIndex === null) return new Set<string>()
  const ids = new Set<string>()
  const inRange = rows.value[result.brokenIndex]
  if (inRange) ids.add(String(inRange.id))
  return ids
})

async function onVerify(): Promise<void> {
  verifying.value = true
  try {
    // 后端 /audit/verify 要求 ISO-8601 Instant，日期区间要先按上海时区转成瞬时点
    const range = dateRangeToIso(filters.dateRange ?? [daysAgoString(30), todayString()])
    if (!range.from || !range.to) {
      ElMessage.warning('请选择校验时间区间')
      return
    }
    verifyResult.value = await verifyAuditChain(range.from, range.to)
    if (verifyResult.value.valid) {
      ElMessage.success(`哈希链校验通过，共 ${verifyResult.value.checkedCount} 条`)
    } else {
      ElMessage.error(verifyResult.value.reason ?? '哈希链校验未通过')
    }
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '校验失败')
  } finally {
    verifying.value = false
  }
}

onMounted(async () => {
  await Promise.all([loadFirstPage(), loadDictionaries()])
})
</script>

<style scoped>
.chain-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.chain-card__title {
  font-weight: 600;
}

.chain-card__result {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
}

.chain {
  display: flex;
  align-items: center;
  gap: 6px;
  overflow-x: auto;
  padding: 4px 2px 8px;
}

.chain__node {
  min-width: 106px;
  border: 1px solid var(--wxmc-border);
  border-radius: 8px;
  padding: 8px 10px;
  background: #f8fafc;
  flex: none;
}

.chain__node--broken {
  border-color: var(--wxmc-danger);
  background: #fff5f5;
}

.chain__hash {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-color-primary);
}

.chain__meta {
  font-size: 12px;
  margin-top: 2px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chain__time {
  font-size: 11px;
  color: var(--wxmc-text-secondary);
}

.chain__link {
  color: #cbd5e1;
  flex: none;
}

.chain__note {
  margin: 4px 0 0;
  font-size: 12px;
}

.list-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--wxmc-border);
  font-size: 13px;
  gap: 12px;
  flex-wrap: wrap;
}

.action-code {
  margin-left: 6px;
  font-family: var(--wxmc-mono);
  font-size: 11px;
  color: #94a3b8;
}

.chain-tag {
  color: #64748b;
}
</style>
