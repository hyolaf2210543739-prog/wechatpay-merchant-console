<template>
  <div class="page">
    <PageHeader title="个人设置" description="账号信息、两步验证绑定；修改密码请走独立页面（改密后需重新登录）。">
      <template #actions>
        <el-button type="primary" plain @click="router.push('/change-password')">修改密码</el-button>
      </template>
    </PageHeader>

    <el-alert
      v-if="needMfa"
      type="warning"
      show-icon
      :closable="false"
      title="后端提示需要先完成动态码绑定（10008），请在此页面扫码绑定后再继续操作。"
    />

    <div class="profile-grid">
      <section class="card">
        <div class="card__title">账号信息</div>
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="账号">{{ auth.user?.username ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="姓名">{{ auth.user?.displayName ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="用户 ID">
            <span class="mono">{{ auth.user?.userId ?? '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="角色">
            <el-tag v-for="role in auth.roles" :key="role" size="small" effect="plain" style="margin-right: 4px">
              {{ role }}
            </el-tag>
            <span v-if="auth.roles.length === 0" class="text-secondary">未分配</span>
          </el-descriptions-item>
          <el-descriptions-item label="数据权限">
            <el-tag size="small" effect="plain" :type="dictOf('dataScope', auth.dataScope.type).effect">
              {{ labelOf('dataScope', auth.dataScope.type) }}
            </el-tag>
            <span v-if="auth.dataScope.type !== 'ALL'" class="text-secondary" style="margin-left: 8px">
              商户 {{ auth.dataScope.merchantIds.length }} 个 · 门店 {{ auth.dataScope.storeIds.length }} 个
            </span>
          </el-descriptions-item>
          <el-descriptions-item label="动态码">
            <el-tag :type="auth.mfaBound ? 'success' : 'warning'" size="small" effect="plain">
              {{ auth.mfaBound ? '已绑定' : '未绑定' }}
            </el-tag>
          </el-descriptions-item>
        </el-descriptions>

        <div class="perm-head">当前账号的权限点（{{ auth.permissions.length }}）</div>
        <div class="perm-list">
          <el-tag v-for="code in auth.permissions" :key="code" size="small" effect="plain" type="info">
            {{ code }}
          </el-tag>
          <span v-if="auth.permissions.length === 0" class="text-secondary">无</span>
        </div>
      </section>

      <div class="profile-right">
        <section class="card">
          <div class="card__title">
            两步验证（TOTP）
            <small>绑定后登录需要输入 6 位动态码</small>
          </div>
          <el-alert
            v-if="auth.mfaBound"
            type="success"
            :closable="false"
            show-icon
            title="当前账号已绑定动态码，登录时需输入 6 位验证码。"
          />
          <template v-else>
            <el-button type="primary" plain :loading="binding" @click="onBindMfa">开始绑定</el-button>
            <div v-if="bindResult" class="bind-result">
              <p class="text-secondary">
                请在认证器 App 中添加以下密钥（或把 otpauth 链接生成二维码后扫描）：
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

        <section class="card">
          <div class="card__title">会话与安全</div>
          <el-descriptions :column="1" border size="small">
            <el-descriptions-item label="访问令牌">仅保存在内存，刷新页面即失效</el-descriptions-item>
            <el-descriptions-item label="刷新令牌">
              默认存于 sessionStorage（关闭标签页即清除），可由 VITE_REFRESH_TOKEN_STORAGE 改为纯内存
            </el-descriptions-item>
            <el-descriptions-item label="令牌失效">
              令牌重放（10009）会立刻清空会话并要求重新登录；登录态过期（10002）会自动单飞刷新
            </el-descriptions-item>
          </el-descriptions>
          <el-button class="logout-btn" type="danger" plain @click="onLogout">退出登录</el-button>
        </section>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import { bindMfa, confirmMfaBind } from '@/api/auth'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import type { MfaBindResult } from '@/api/types'
import { dictOf, labelOf } from '@/utils/dict'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()

/** 由 http 层在收到 10008（MFA_REQUIRED）时带上 needMfa=1 */
const needMfa = computed(() => route.query.needMfa === '1')

/* ---- MFA ---- */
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
    bindResult.value = null
    bindCode.value = ''
    await auth.loadProfile()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '绑定失败')
  } finally {
    confirming.value = false
  }
}

async function onLogout(): Promise<void> {
  await auth.logout()
  ElMessage.success('已退出登录')
  await router.replace({ name: 'login' })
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

.logout-btn {
  margin-top: 14px;
}

@media (max-width: 1100px) {
  .profile-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
