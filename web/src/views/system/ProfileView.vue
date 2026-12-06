<template>
  <div class="page">
    <PageHeader title="个人设置" description="账号信息、修改密码与两步验证绑定。访问令牌只保存在内存中。" />

    <div class="profile-grid">
      <section class="card">
        <div class="card__title">账号信息</div>
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="账号">{{ auth.user?.username ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="姓名">{{ auth.user?.displayName ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="角色">
            <el-tag v-for="role in auth.roles" :key="role" size="small" effect="plain" style="margin-right: 4px">
              {{ role }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="数据权限">{{ scopeLabel }}</el-descriptions-item>
          <el-descriptions-item label="权限点数量">{{ auth.permissions.length }}</el-descriptions-item>
        </el-descriptions>

        <div class="perm-head">当前账号的权限点</div>
        <div class="perm-list">
          <el-tag v-for="code in auth.permissions" :key="code" size="small" effect="plain" type="info">
            {{ code }}
          </el-tag>
          <span v-if="auth.permissions.length === 0" class="text-secondary">无</span>
        </div>
      </section>

      <div class="profile-right">
        <section class="card">
          <div class="card__title">修改密码</div>
          <el-form ref="pwdFormRef" :model="pwdForm" :rules="pwdRules" label-width="110px">
            <el-form-item label="当前密码" prop="oldPassword">
              <el-input v-model="pwdForm.oldPassword" type="password" show-password autocomplete="current-password" />
            </el-form-item>
            <el-form-item label="新密码" prop="newPassword">
              <el-input v-model="pwdForm.newPassword" type="password" show-password autocomplete="new-password" />
            </el-form-item>
            <el-form-item label="确认新密码" prop="confirmPassword">
              <el-input v-model="pwdForm.confirmPassword" type="password" show-password autocomplete="new-password" />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="savingPwd" @click="submitPassword">保存新密码</el-button>
            </el-form-item>
          </el-form>
        </section>

        <section class="card">
          <div class="card__title">
            两步验证（TOTP）
            <small>绑定后登录需要输入动态码</small>
          </div>
          <el-alert
            v-if="mfaBound"
            type="success"
            :closable="false"
            show-icon
            title="当前账号已绑定动态码，登录时需输入 6 位验证码。"
          />
          <template v-else>
            <el-button type="primary" plain :loading="binding" @click="onBindMfa">开始绑定</el-button>
            <div v-if="bindResult" class="bind-result">
              <p class="text-secondary">
                请在认证器 App 中添加以下密钥（或直接扫描 otpauth 链接生成的二维码）：
              </p>
              <div class="secret-box mono">{{ bindResult.secretBase32 }}</div>
              <div class="secret-box mono secret-box--uri">{{ bindResult.otpauthUri }}</div>
              <el-form label-width="96px" style="margin-top: 12px">
                <el-form-item label="动态码" required>
                  <el-input v-model="bindCode" maxlength="6" placeholder="6 位数字" class="code-input" />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="confirming" @click="onConfirmBind">确认绑定</el-button>
                </el-form-item>
              </el-form>
            </div>
          </template>
        </section>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import { bindMfa, changePassword, confirmMfaBind } from '@/api/auth'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import type { MfaBindResult } from '@/api/types'

const auth = useAuthStore()

const scopeLabel = computed(() => {
  const map: Record<string, string> = { ALL: '全部数据', MERCHANT: '指定商户', STORE: '指定门店', SELF: '仅本人' }
  return map[auth.dataScope.type] ?? auth.dataScope.type
})

/* ---- 修改密码 ---- */
const pwdFormRef = ref<FormInstance>()
const savingPwd = ref(false)
const pwdForm = reactive({ oldPassword: '', newPassword: '', confirmPassword: '' })

const pwdRules: FormRules<typeof pwdForm> = {
  oldPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 8, message: '新密码至少 8 位', trigger: 'blur' },
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (value !== pwdForm.newPassword) callback(new Error('两次输入的新密码不一致'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
}

async function submitPassword(): Promise<void> {
  const valid = await pwdFormRef.value?.validate().catch(() => false)
  if (!valid) return
  savingPwd.value = true
  try {
    await changePassword({ oldPassword: pwdForm.oldPassword, newPassword: pwdForm.newPassword })
    ElMessage.success('密码已更新，请使用新密码重新登录')
    pwdForm.oldPassword = ''
    pwdForm.newPassword = ''
    pwdForm.confirmPassword = ''
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '修改密码失败')
  } finally {
    savingPwd.value = false
  }
}

/* ---- MFA ---- */
/**
 * 说明：契约里的 GET /auth/me 未返回 mfaBound 字段，因此这里用本地状态表示。
 * 已建议后端在 /auth/me 增加 mfaBound: boolean（见交付报告中的契约偏差）。
 */
const mfaBound = ref(false)
const binding = ref(false)
const confirming = ref(false)
const bindResult = ref<MfaBindResult | null>(null)
const bindCode = ref('')

async function onBindMfa(): Promise<void> {
  binding.value = true
  try {
    bindResult.value = await bindMfa()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '获取密钥失败')
  } finally {
    binding.value = false
  }
}

async function onConfirmBind(): Promise<void> {
  if (!/^\d{6}$/.test(bindCode.value)) {
    ElMessage.warning('请输入 6 位动态码')
    return
  }
  confirming.value = true
  try {
    await confirmMfaBind(bindCode.value)
    ElMessage.success('动态码绑定成功')
    mfaBound.value = true
    bindResult.value = null
    bindCode.value = ''
    await auth.loadProfile()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '绑定失败')
  } finally {
    confirming.value = false
  }
}
</script>

<style scoped>
.profile-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.15fr);
  gap: 16px;
  align-items: start;
}

.profile-right {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.perm-head {
  margin: 16px 0 8px;
  font-size: 13px;
  font-weight: 600;
}

.perm-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 180px;
  overflow: auto;
}

.bind-result {
  margin-top: 14px;
}

.secret-box {
  background: #f8fafc;
  border: 1px dashed var(--wxmc-border);
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 12px;
  word-break: break-all;
  margin-bottom: 8px;
}

.secret-box--uri {
  color: var(--wxmc-text-secondary);
}

.code-input :deep(input) {
  letter-spacing: 6px;
  font-family: var(--wxmc-mono);
}

@media (max-width: 1100px) {
  .profile-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
