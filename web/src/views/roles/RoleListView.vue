<template>
  <div class="page">
    <PageHeader title="角色与权限" description="RBAC + 数据权限；权限点勾选矩阵决定菜单与按钮可见性。">
      <template #actions>
        <el-button v-permission="'role:create'" type="primary" @click="openCreate">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />新增角色
        </el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card card--flush">
      <el-table v-loading="loading" :data="roles" row-key="code" stripe style="width: 100%">
        <el-table-column prop="code" label="角色编码" width="160">
          <template #default="{ row }"><span class="mono">{{ row.code }}</span></template>
        </el-table-column>
        <el-table-column prop="name" label="名称" width="140" />
        <el-table-column prop="description" label="说明" min-width="220" show-overflow-tooltip />
        <el-table-column label="权限点" width="110" align="right" class-name="num-cell">
          <template #default="{ row }">{{ row.permissions.length }}</template>
        </el-table-column>
        <el-table-column label="数据权限" width="130">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ scopeLabel(row.dataScope.type) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="用户数" width="90" align="right" class-name="num-cell">
          <template #default="{ row }">{{ row.userCount }}</template>
        </el-table-column>
        <el-table-column label="内置" width="80">
          <template #default="{ row }">
            <el-tag v-if="row.builtin" size="small" type="info" effect="plain">内置</el-tag>
            <span v-else class="text-secondary">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button
              v-permission="'role:update'"
              link
              type="primary"
              size="small"
              :disabled="row.builtin"
              @click="openEdit(row)"
            >
              编辑权限
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="暂无角色" />
        </template>
      </el-table>
    </section>

    <!-- 权限矩阵 -->
    <el-drawer v-model="drawerVisible" :title="drawerTitle" size="720px" :close-on-click-modal="false">
      <el-form :model="form" label-width="90px">
        <el-form-item label="角色编码">
          <el-input v-model="form.code" :disabled="editingCode !== null" placeholder="大写字母开头，如 FINANCE_ASSIST" />
        </el-form-item>
        <el-form-item label="角色名称">
          <el-input v-model="form.name" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="form.description" type="textarea" :rows="2" />
        </el-form-item>
        <el-form-item label="数据权限">
          <el-select v-model="form.dataScope.type" style="width: 220px">
            <el-option label="全部数据" value="ALL" />
            <el-option label="指定商户" value="MERCHANT" />
            <el-option label="指定门店" value="STORE" />
            <el-option label="仅本人" value="SELF" />
          </el-select>
          <div v-if="form.dataScope.type !== 'ALL'" class="scope-hint text-secondary">
            {{
              form.dataScope.type === 'MERCHANT'
                ? '仅能查看所选商户的数据（商户范围由后端按用户绑定关系下发）'
                : form.dataScope.type === 'STORE'
                  ? '仅能查看所选门店的数据'
                  : '仅能查看本人创建的数据'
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
                {{ item.name }}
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
            <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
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
import { createRole, listPermissions, listRoles, updateRole } from '@/api/users'
import { ApiError } from '@/api/http'
import type { DataScope, PermissionItem, RoleItem } from '@/api/types'

const roles = ref<RoleItem[]>([])
const permissions = ref<PermissionItem[]>([])
const loading = ref(false)
const errorMessage = ref('')

const permissionGroups = computed(() => {
  const groups = new Map<string, PermissionItem[]>()
  permissions.value.forEach((item) => {
    const list = groups.get(item.group) ?? []
    list.push(item)
    groups.set(item.group, list)
  })
  return Array.from(groups.entries()).map(([group, items]) => ({ group, items }))
})

function scopeLabel(type: string): string {
  const map: Record<string, string> = { ALL: '全部数据', MERCHANT: '指定商户', STORE: '指定门店', SELF: '仅本人' }
  return map[type] ?? type
}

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

/* ---- 编辑 / 新增 ---- */
const drawerVisible = ref(false)
const saving = ref(false)
const editingCode = ref<string | null>(null)
const form = reactive({
  code: '',
  name: '',
  description: '',
  permissions: [] as string[],
  dataScope: { type: 'ALL', merchantIds: [], storeIds: [] } as DataScope,
})

const drawerTitle = computed(() => (editingCode.value ? `编辑角色 ${editingCode.value}` : '新增角色'))

function openCreate(): void {
  editingCode.value = null
  form.code = ''
  form.name = ''
  form.description = ''
  form.permissions = []
  form.dataScope = { type: 'ALL', merchantIds: [], storeIds: [] }
  drawerVisible.value = true
}

function openEdit(role: RoleItem): void {
  editingCode.value = role.code
  form.code = role.code
  form.name = role.name
  form.description = role.description
  form.permissions = [...role.permissions]
  form.dataScope = { ...role.dataScope }
  drawerVisible.value = true
}

function isGroupAllSelected(items: PermissionItem[]): boolean {
  return items.length > 0 && items.every((item) => form.permissions.includes(item.code))
}

function isGroupPartiallySelected(items: PermissionItem[]): boolean {
  const selected = items.filter((item) => form.permissions.includes(item.code)).length
  return selected > 0 && selected < items.length
}

function toggleGroup(items: PermissionItem[], checked: boolean): void {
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
    const payload = {
      name: form.name.trim(),
      description: form.description.trim(),
      permissions: form.permissions,
      dataScope: form.dataScope,
    }
    if (editingCode.value) await updateRole(editingCode.value, payload)
    else await createRole(form.code.trim().toUpperCase(), payload)
    ElMessage.success('已保存')
    drawerVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '保存失败')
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

.scope-hint {
  font-size: 12px;
  margin-top: 4px;
}

.drawer-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
</style>
