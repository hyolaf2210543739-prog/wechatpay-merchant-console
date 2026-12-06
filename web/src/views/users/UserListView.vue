<template>
  <div class="page">
    <PageHeader title="用户管理" description="账号、角色分配与密码重置；角色决定权限点集合。">
      <template #actions>
        <el-button v-permission="'user:create'" type="primary" @click="openCreate">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />新增用户
        </el-button>
        <el-button :loading="loading" @click="reload">刷新</el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="reload">
        <el-form-item label="关键词">
          <el-input v-model="keyword" placeholder="账号 / 姓名" clearable style="width: 220px" @keyup.enter="reload" />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="status" placeholder="全部" clearable style="width: 140px">
            <el-option label="正常" value="ACTIVE" />
            <el-option label="已停用" value="DISABLED" />
            <el-option label="已锁定" value="LOCKED" />
          </el-select>
        </el-form-item>
        <el-form-item label=" ">
          <el-button type="primary" @click="reload">查询</el-button>
          <el-button @click="reset">重置</el-button>
        </el-form-item>
      </el-form>
    </section>

    <section class="card card--flush">
      <el-table v-loading="loading" :data="items" row-key="id" stripe style="width: 100%">
        <el-table-column prop="username" label="账号" width="150">
          <template #default="{ row }"><span class="mono">{{ row.username }}</span></template>
        </el-table-column>
        <el-table-column prop="displayName" label="姓名" width="150" />
        <el-table-column label="手机号" width="140">
          <template #default="{ row }"><span class="mono">{{ maskMiddle(row.mobile, 3, 4) }}</span></template>
        </el-table-column>
        <el-table-column label="角色" min-width="180">
          <template #default="{ row }">
            <el-tag v-for="role in row.roles" :key="role" size="small" effect="plain" style="margin-right: 4px">
              {{ role }}
            </el-tag>
            <span v-if="row.roles.length === 0" class="text-secondary">未分配</span>
          </template>
        </el-table-column>
        <el-table-column label="两步验证" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.mfaBound" size="small" type="success" effect="plain">已绑定</el-tag>
            <el-tag v-else size="small" type="info" effect="plain">未绑定</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }"><StatusTag kind="userStatus" :status="row.status" /></template>
        </el-table-column>
        <el-table-column label="最近登录" width="170">
          <template #default="{ row }">
            <span class="text-secondary">{{ formatDateTime(row.lastLoginAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="240" fixed="right">
          <template #default="{ row }">
            <el-button v-permission="'user:update'" link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button v-permission="'user:assign-role'" link type="primary" size="small" @click="openRoles(row)">分配角色</el-button>
            <el-button v-permission="'user:reset-password'" link type="danger" size="small" @click="onResetPassword(row)">重置密码</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="没有符合条件的用户" />
        </template>
      </el-table>

      <div class="list-foot">
        <span class="text-secondary">已加载 {{ items.length }} 个用户</span>
        <el-button v-if="hasMore" :loading="loadingMore" size="small" @click="loadMore">加载更多</el-button>
      </div>
    </section>

    <!-- 新增用户 -->
    <el-dialog v-model="createVisible" title="新增用户" width="520px" :close-on-click-modal="false">
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-width="100px">
        <el-form-item label="账号" prop="username">
          <el-input v-model="createForm.username" placeholder="登录账号，字母数字下划线" />
        </el-form-item>
        <el-form-item label="姓名" prop="displayName">
          <el-input v-model="createForm.displayName" />
        </el-form-item>
        <el-form-item label="初始密码" prop="password">
          <el-input v-model="createForm.password" show-password placeholder="至少 8 位" />
        </el-form-item>
        <el-form-item label="手机号">
          <el-input v-model="createForm.mobile" placeholder="选填" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="createForm.roles" multiple style="width: 100%" placeholder="可稍后再分配">
            <el-option v-for="role in roles" :key="role.code" :label="`${role.name}（${role.code}）`" :value="role.code" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">提交</el-button>
      </template>
    </el-dialog>

    <!-- 编辑用户 -->
    <el-dialog v-model="editVisible" title="编辑用户" width="480px" :close-on-click-modal="false">
      <el-form label-width="90px">
        <el-form-item label="姓名">
          <el-input v-model="editForm.displayName" />
        </el-form-item>
        <el-form-item label="手机号">
          <el-input v-model="editForm.mobile" />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="editForm.status" style="width: 100%">
            <el-option label="正常" value="ACTIVE" />
            <el-option label="已停用" value="DISABLED" />
            <el-option label="已锁定" value="LOCKED" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editing" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 分配角色 -->
    <el-dialog v-model="roleVisible" title="分配角色" width="480px" :close-on-click-modal="false">
      <p class="text-secondary" style="margin-top: 0">
        用户：{{ roleTarget?.displayName }}（{{ roleTarget?.username }}）
      </p>
      <el-checkbox-group v-model="selectedRoles" class="role-choices">
        <el-checkbox v-for="role in roles" :key="role.code" :value="role.code" :label="role.code">
          {{ role.name }}
          <span class="text-secondary" style="font-size: 12px">（{{ role.permissions.length }} 个权限点）</span>
        </el-checkbox>
      </el-checkbox-group>
      <template #footer>
        <el-button @click="roleVisible = false">取消</el-button>
        <el-button type="primary" :loading="assigning" @click="submitRoles">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import { useCursorPagination } from '@/composables/useCursorPagination'
import {
  assignUserRoles,
  createUser,
  listRoles,
  listUsers,
  patchUser,
  resetUserPassword,
} from '@/api/users'
import { ApiError } from '@/api/http'
import type { RoleItem, UserItem, UserStatus } from '@/api/types'
import { formatDateTime } from '@/utils/datetime'
import { maskMiddle } from '@/utils/format'

const keyword = ref('')
const status = ref('')
const roles = ref<RoleItem[]>([])

const { items, loading, loadingMore, hasMore, errorMessage, loadFirstPage, loadMore } =
  useCursorPagination<UserItem>((cursor, limit) =>
    listUsers({ cursor, limit, keyword: keyword.value.trim(), status: status.value }),
  )

function reload(): void {
  void loadFirstPage()
}

function reset(): void {
  keyword.value = ''
  status.value = ''
  reload()
}

async function loadRoles(): Promise<void> {
  try {
    roles.value = await listRoles()
  } catch {
    roles.value = []
  }
}

/* ---- 新增 ---- */
const createVisible = ref(false)
const creating = ref(false)
const createFormRef = ref<FormInstance>()
const createForm = reactive({ username: '', displayName: '', password: '', mobile: '', roles: [] as string[] })

const createRules: FormRules<typeof createForm> = {
  username: [
    { required: true, message: '请输入账号', trigger: 'blur' },
    { pattern: /^[a-zA-Z][a-zA-Z0-9_]{2,31}$/, message: '字母开头，3~32 位字母数字下划线', trigger: 'blur' },
  ],
  displayName: [{ required: true, message: '请输入姓名', trigger: 'blur' }],
  password: [
    { required: true, message: '请输入初始密码', trigger: 'blur' },
    { min: 8, message: '密码至少 8 位', trigger: 'blur' },
  ],
}

function openCreate(): void {
  createForm.username = ''
  createForm.displayName = ''
  createForm.password = ''
  createForm.mobile = ''
  createForm.roles = []
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) return
  creating.value = true
  try {
    await createUser({
      username: createForm.username.trim(),
      displayName: createForm.displayName.trim(),
      password: createForm.password,
      mobile: createForm.mobile.trim() || undefined,
      roles: createForm.roles,
    })
    ElMessage.success('用户已创建')
    createVisible.value = false
    reload()
    await loadRoles()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建用户失败')
  } finally {
    creating.value = false
  }
}

/* ---- 编辑 ---- */
const editVisible = ref(false)
const editing = ref(false)
const editTarget = ref<UserItem | null>(null)
const editForm = reactive({ displayName: '', mobile: '', status: 'ACTIVE' as UserStatus })

function openEdit(row: UserItem): void {
  editTarget.value = row
  editForm.displayName = row.displayName
  editForm.mobile = row.mobile ?? ''
  editForm.status = row.status
  editVisible.value = true
}

async function submitEdit(): Promise<void> {
  if (!editTarget.value) return
  editing.value = true
  try {
    await patchUser(editTarget.value.id, {
      displayName: editForm.displayName.trim(),
      mobile: editForm.mobile.trim() || undefined,
      status: editForm.status,
    })
    ElMessage.success('已保存')
    editVisible.value = false
    reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '保存失败')
  } finally {
    editing.value = false
  }
}

/* ---- 分配角色 ---- */
const roleVisible = ref(false)
const assigning = ref(false)
const roleTarget = ref<UserItem | null>(null)
const selectedRoles = ref<string[]>([])

function openRoles(row: UserItem): void {
  roleTarget.value = row
  selectedRoles.value = [...row.roles]
  roleVisible.value = true
}

async function submitRoles(): Promise<void> {
  if (!roleTarget.value) return
  assigning.value = true
  try {
    await assignUserRoles(roleTarget.value.id, selectedRoles.value)
    ElMessage.success('角色已更新，用户需重新登录后生效')
    roleVisible.value = false
    reload()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '分配角色失败')
  } finally {
    assigning.value = false
  }
}

/* ---- 重置密码 ---- */
async function onResetPassword(row: UserItem): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认重置「${row.displayName}」的密码？系统会生成一次性临时密码并要求其下次登录修改。`,
      '重置密码',
      { confirmButtonText: '重置', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    const result = await resetUserPassword(row.id)
    await ElMessageBox.alert(`临时密码：${result.tempPassword}`, '请通过安全渠道转交，且仅显示一次', {
      confirmButtonText: '我已记录',
    })
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '重置密码失败')
  }
}

onMounted(async () => {
  await Promise.all([loadFirstPage(), loadRoles()])
})
</script>

<style scoped>
.list-foot {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 12px;
  font-size: 13px;
  border-top: 1px solid var(--wxmc-border);
}

.role-choices {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
</style>
