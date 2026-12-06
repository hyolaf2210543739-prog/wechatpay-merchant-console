<template>
  <div class="page">
    <PageHeader title="用户管理" description="账号、角色分配与密码重置；角色决定权限点集合与数据范围。">
      <template #actions>
        <el-button v-permission="'user:manage'" type="primary" @click="openCreate">
          <AppIcon name="plus" :size="15" style="margin-right: 5px" />新增用户
        </el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" show-icon :closable="false" />

    <section class="card">
      <el-form class="filter-bar" @submit.prevent="applyFilter">
        <el-form-item label="关键词">
          <el-input v-model="keyword" placeholder="账号 / 姓名" clearable style="width: 220px" @keyup.enter="applyFilter" />
        </el-form-item>
        <el-form-item label=" ">
          <el-button type="primary" @click="applyFilter">查询</el-button>
          <el-button @click="reset">重置</el-button>
        </el-form-item>
      </el-form>
    </section>

    <section class="card card--flush">
      <el-table v-loading="loading" :data="filtered" row-key="id" stripe style="width: 100%">
        <el-table-column label="账号" width="150">
          <template #default="{ row }"><span class="mono">{{ row.username }}</span></template>
        </el-table-column>
        <el-table-column prop="displayName" label="姓名" width="150" />
        <el-table-column label="角色" min-width="200">
          <template #default="{ row }">
            <el-tag v-for="role in row.roles" :key="role" size="small" effect="plain" style="margin-right: 4px">
              {{ role }}
            </el-tag>
            <span v-if="row.roles.length === 0" class="text-secondary">未分配</span>
          </template>
        </el-table-column>
        <el-table-column label="数据范围" width="120">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="dictOf('dataScope', row.dataScopeType).effect">
              {{ labelOf('dataScope', row.dataScopeType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="动态码" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.mfaEnabled" size="small" type="success" effect="plain">已绑定</el-tag>
            <el-tag v-else size="small" type="info" effect="plain">未绑定</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }"><StatusTag kind="userStatus" :status="row.status" /></template>
        </el-table-column>
        <el-table-column label="强制改密" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.mustChangePassword" size="small" type="warning" effect="plain">是</el-tag>
            <span v-else class="text-secondary">否</span>
          </template>
        </el-table-column>
        <el-table-column label="最近登录" width="170">
          <template #default="{ row }">
            <span class="text-secondary">{{ formatDateTime(row.lastLoginAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="240" fixed="right">
          <template #default="{ row }">
            <el-button v-permission="'user:manage'" link type="primary" size="small" @click="openResetPassword(row as UserView)">
              重置密码
            </el-button>
            <el-button v-permission="'role:manage'" link type="primary" size="small" @click="openRoles(row as UserView)">
              分配角色
            </el-button>
            <el-button
              v-if="row.status === 'ACTIVE'"
              v-permission="'user:manage'"
              link
              type="danger"
              size="small"
              @click="openDisable(row as UserView)"
            >
              停用
            </el-button>
            <el-button v-else v-permission="'user:manage'" link type="success" size="small" @click="onEnable(row as UserView)">
              启用
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <EmptyState description="没有符合条件的用户" />
        </template>
      </el-table>

      <div class="list-foot">
        <span class="text-secondary">共 {{ users.length }} 个用户（limit/offset 拉取，最多 {{ PAGE_SIZE }} 条）</span>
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
          <div class="text-secondary" style="font-size: 12px">新用户首次登录会被强制要求修改密码</div>
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="createForm.roleCodes" multiple style="width: 100%" placeholder="可稍后再分配">
            <el-option v-for="role in roles" :key="role.code" :label="`${role.name}（${role.code}）`" :value="role.code" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">提交</el-button>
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

    <!-- 重置密码 -->
    <el-dialog v-model="resetVisible" title="重置密码" width="460px" :close-on-click-modal="false">
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="重置后该用户下次登录会被强制要求修改密码，请通过安全渠道把新密码转交本人。"
        style="margin-bottom: 14px"
      />
      <el-form label-width="96px">
        <el-form-item label="新密码" required>
          <el-input v-model="resetInput" show-password placeholder="至少 8 位" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resetVisible = false">取消</el-button>
        <el-button type="primary" :loading="resetting" @click="submitResetPassword">确认重置</el-button>
      </template>
    </el-dialog>

    <!-- 停用用户 -->
    <el-dialog v-model="disableVisible" title="停用用户" width="440px" :close-on-click-modal="false">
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
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import type { FormInstance, FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import AppIcon from '@/components/AppIcon.vue'
import StatusTag from '@/components/StatusTag.vue'
import EmptyState from '@/components/EmptyState.vue'
import {
  createUser,
  disableUser,
  enableUser,
  listRoles,
  listUsers,
  replaceUserRoles,
  resetUserPassword,
} from '@/api/users'
import { ApiError } from '@/api/http'
import type { RoleView, UserView } from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'
import { formatDateTime } from '@/utils/datetime'

const PAGE_SIZE = 200

const users = ref<UserView[]>([])
const roles = ref<RoleView[]>([])
const loading = ref(false)
const errorMessage = ref('')
const keyword = ref('')
const applied = ref('')

/** 后端 /users 只支持 limit+offset，没有关键词检索，这里做本地过滤 */
const filtered = computed(() => {
  const term = applied.value.trim()
  if (term === '') return users.value
  return users.value.filter(
    (user) => user.username.includes(term) || user.displayName.includes(term),
  )
})

function applyFilter(): void {
  applied.value = keyword.value
}

function reset(): void {
  keyword.value = ''
  applied.value = ''
  void load()
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const [userList, roleList] = await Promise.all([listUsers({ limit: PAGE_SIZE }), listRoles()])
    users.value = userList
    roles.value = roleList
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '加载用户失败'
  } finally {
    loading.value = false
  }
}

/* ---- 新增 ---- */
const createVisible = ref(false)
const creating = ref(false)
const createFormRef = ref<FormInstance>()
const createForm = reactive({ username: '', displayName: '', password: '', roleCodes: [] as string[] })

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
  createForm.roleCodes = []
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
      roleCodes: createForm.roleCodes,
    })
    ElMessage.success('用户已创建')
    createVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '创建用户失败')
  } finally {
    creating.value = false
  }
}

/* ---- 分配角色 ---- */
const roleVisible = ref(false)
const assigning = ref(false)
const roleTarget = ref<UserView | null>(null)
const selectedRoles = ref<string[]>([])

function openRoles(row: UserView): void {
  roleTarget.value = row
  selectedRoles.value = [...row.roles]
  roleVisible.value = true
}

async function submitRoles(): Promise<void> {
  if (!roleTarget.value) return
  assigning.value = true
  try {
    await replaceUserRoles(roleTarget.value.id, selectedRoles.value)
    ElMessage.success('角色已更新，用户需重新登录后生效')
    roleVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '分配角色失败')
  } finally {
    assigning.value = false
  }
}

/* ---- 重置密码 ---- */
const resetVisible = ref(false)
const resetting = ref(false)
const resetInput = ref('')
const resetTarget = ref<UserView | null>(null)

function openResetPassword(row: UserView): void {
  resetTarget.value = row
  resetInput.value = ''
  resetVisible.value = true
}

async function submitResetPassword(): Promise<void> {
  if (!resetTarget.value) return
  if (resetInput.value.length < 8) {
    ElMessage.warning('新密码至少 8 位')
    return
  }
  resetting.value = true
  try {
    await resetUserPassword(resetTarget.value.id, resetInput.value)
    ElMessage.success('密码已重置，该用户下次登录需强制改密')
    resetVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '重置密码失败')
  } finally {
    resetting.value = false
  }
}

/* ---- 启停用 ---- */
const disableVisible = ref(false)
const disabling = ref(false)
const disableReason = ref('')
const disableTarget = ref<UserView | null>(null)

function openDisable(row: UserView): void {
  disableTarget.value = row
  disableReason.value = ''
  disableVisible.value = true
}

async function submitDisable(): Promise<void> {
  if (!disableTarget.value) return
  if (disableReason.value.trim() === '') {
    ElMessage.warning('请填写停用原因')
    return
  }
  disabling.value = true
  try {
    await disableUser(disableTarget.value.id, disableReason.value.trim())
    ElMessage.success('用户已停用')
    disableVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '停用失败')
  } finally {
    disabling.value = false
  }
}

async function onEnable(row: UserView): Promise<void> {
  try {
    await enableUser(row.id)
    ElMessage.success('用户已启用')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '启用失败')
  }
}

onMounted(load)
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
