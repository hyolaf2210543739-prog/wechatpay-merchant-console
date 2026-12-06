<template>
  <div class="page">
    <PageHeader title="角色与权限" description="RBAC + 数据权限；权限点勾选矩阵决定菜单与按钮可见性。">
      <template #actions>
        <el-button v-permission="'role:manage'" type="primary" @click="openCreate">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />新增角色
        </el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />
    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="后端目前只提供「新建角色」接口（GET/POST /roles），已有角色请在数据库或后续版本的角色编辑接口中调整。"
    />

    <section class="card card--flush">
      <el-table v-loading="loading" :data="roles" row-key="code" stripe style="width: 100%">
        <el-table-column prop="code" label="角色编码" width="170">
          <template #default="{ row }"><span class="mono">{{ row.code }}</span></template>
        </el-table-column>
        <el-table-column prop="name" label="名称" width="140" />
        <el-table-column label="说明" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ row.description ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="权限点" width="100" align="right" class-name="num-cell">
          <template #default="{ row }">{{ row.permissions.length }}</template>
        </el-table-column>
        <el-table-column label="数据范围" width="130">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="dictOf('dataScope', row.dataScopeType).effect">
              {{ labelOf('dataScope', row.dataScopeType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="权限明细" min-width="240">
          <template #default="{ row }">
            <div class="perm-inline">
              <el-tag v-for="code in row.permissions.slice(0, 6)" :key="code" size="small" effect="plain" type="info">
                {{ code }}
              </el-tag>
              <el-tooltip v-if="row.permissions.length > 6" :content="row.permissions.join('、')" placement="top">
                <el-tag size="small" effect="plain">+{{ row.permissions.length - 6 }}</el-tag>
              </el-tooltip>
            </div>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="暂无角色" />
        </template>
      </el-table>
    </section>

    <!-- 新增角色 + 权限矩阵 -->
    <el-drawer v-model="drawerVisible" title="新增角色" size="720px" :close-on-click-modal="false">
      <el-form :model="form" label-width="96px">
        <el-form-item label="角色编码">
          <el-input v-model="form.code" placeholder="大写字母开头，如 FINANCE_ASSIST" />
        </el-form-item>
        <el-form-item label="角色名称">
          <el-input v-model="form.name" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="form.description" type="textarea" :rows="2" />
        </el-form-item>
        <el-form-item label="数据范围">
          <el-select v-model="form.dataScopeType" style="width: 220px">
            <el-option v-for="item in DATA_SCOPE_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <div v-if="form.dataScopeType !== 'ALL'" class="scope-hint text-secondary">
            {{
              form.dataScopeType === 'MERCHANT'
                ? '仅能查看被授权商户的数据（授权关系由管理员维护，空集合表示一个都看不到）'
                : '仅能查看被授权门店的数据'
            }}
          </div>
        </el-form-item>
      </el-form>

      <div class="matrix-head">
        <span class="matrix-head__title">权限点矩阵</span>
        <div class="matrix-head__actions">
          <el-button size="small" @click="selectAll(true)">全选</el-button>
          <el-button size="small" @click="selectAll(false)">清空</el-button>
        </div>
      </div>

      <el-table :data="permissionGroups" size="small" border class="matrix-table">
        <el-table-column prop="group" label="模块" width="130" />
        <el-table-column label="权限点">
          <template #default="{ row }">
            <el-checkbox-group v-model="form.permissions" class="matrix-checks">
              <el-checkbox v-for="item in row.items" :key="item.code" :value="item.code" :label="item.code">
                {{ item.label }}
                <code class="perm-code">{{ item.code }}</code>
              </el-checkbox>
            </el-checkbox-group>
          </template>
        </el-table-column>
        <el-table-column label="全选" width="80" align="center">
          <template #default="{ row }">
            <el-checkbox
              :model-value="isGroupAllSelected(row.items)"
              :indeterminate="isGroupPartiallySelected(row.items)"
              @change="(value: boolean) => toggleGroup(row.items, value)"
            />
          </template>
        </el-table-column>
      </el-table>

      <template #footer>
        <div class="drawer-footer">
          <span class="text-secondary">共勾选 {{ form.permissions.length }} / {{ permissions.length }} 个权限点</span>
          <div>
            <el-button @click="drawerVisible = false">取消</el-button>
            <el-button type="primary" :loading="saving" @click="submit">创建</el-button>
          </div>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import EmptyState from '@/components/EmptyState.vue'
import { createRole, listPermissions, listRoles } from '@/api/users'
import { ApiError } from '@/api/http'
import type { DataScopeType, PermissionView, RoleView } from '@/api/types'
import { DATA_SCOPE_OPTIONS, dictOf, labelOf } from '@/utils/dict'

const roles = ref<RoleView[]>([])
const permissions = ref<PermissionView[]>([])
const loading = ref(false)
const errorMessage = ref('')

/** 权限码形如 `order:read`，按前缀分组成"模块"行 */
const MODULE_LABELS: Record<string, string> = {
  order: '订单',
  refund: '退款',
  merchant: '商户',
  cert: '证书',
  reconcile: '对账',
  report: '报表',
  data: '数据',
  user: '用户',
  role: '角色',
  audit: '审计',
  config: '系统',
}

const permissionGroups = computed(() => {
  const groups = new Map<string, PermissionView[]>()
  permissions.value.forEach((item) => {
    const module = item.code.split(':')[0] ?? item.code
    const list = groups.get(module) ?? []
    list.push(item)
    groups.set(module, list)
  })
  return Array.from(groups.entries()).map(([module, items]) => ({
    group: MODULE_LABELS[module] ?? module,
    items,
  }))
})

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const [roleList, permissionList] = await Promise.all([listRoles(), listPermissions()])
    roles.value = roleList
    permissions.value = permissionList
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载角色失败'
  } finally {
    loading.value = false
  }
}

/* ---- 新增 ---- */
const drawerVisible = ref(false)
const saving = ref(false)
const form = reactive({
  code: '',
  name: '',
  description: '',
  permissions: [] as string[],
  dataScopeType: 'ALL' as DataScopeType,
})

function openCreate(): void {
  form.code = ''
  form.name = ''
  form.description = ''
  form.permissions = []
  form.dataScopeType = 'ALL'
  drawerVisible.value = true
}

function isGroupAllSelected(items: PermissionView[]): boolean {
  return items.length > 0 && items.every((item) => form.permissions.includes(item.code))
}

function isGroupPartiallySelected(items: PermissionView[]): boolean {
  const selected = items.filter((item) => form.permissions.includes(item.code)).length
  return selected > 0 && selected < items.length
}

function toggleGroup(items: PermissionView[], checked: boolean): void {
  const codes = items.map((item) => item.code)
  if (checked) {
    form.permissions = Array.from(new Set([...form.permissions, ...codes]))
  } else {
    form.permissions = form.permissions.filter((code) => !codes.includes(code))
  }
}

function selectAll(checked: boolean): void {
  form.permissions = checked ? permissions.value.map((item) => item.code) : []
}

async function submit(): Promise<void> {
  if (form.code.trim() === '' || form.name.trim() === '') {
    ElMessage.warning('角色编码与名称必填')
    return
  }
  saving.value = true
  try {
    await createRole({
      code: form.code.trim().toUpperCase(),
      name: form.name.trim(),
      description: form.description.trim() || undefined,
      permissions: form.permissions,
      dataScopeType: form.dataScopeType,
    })
    ElMessage.success('角色已创建')
    drawerVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建角色失败')
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.matrix-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 16px 0 10px;
}

.matrix-head__title {
  font-weight: 600;
  font-size: 14px;
}

.matrix-table :deep(.el-table__cell) {
  vertical-align: top;
}

.matrix-checks {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 18px;
}

.matrix-checks :deep(.el-checkbox) {
  margin-right: 0;
  height: 26px;
}

.perm-code {
  margin-left: 4px;
  font-family: var(--wxmc-mono);
  font-size: 11px;
  color: #94a3b8;
}

.perm-inline {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.scope-hint {
  font-size: 12px;
  margin-top: 4px;
  width: 100%;
}

.drawer-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
</style>
