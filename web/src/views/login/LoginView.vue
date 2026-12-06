<template>
  <div class="login-page">
    <div class="login-aside">
      <div class="login-aside__inner">
        <div class="login-aside__brand">
          <span class="login-aside__logo">¥</span>
          <span>微信支付多商户管理后台</span>
        </div>
        <h2>把多商户号、证书、订单和对账<br />收进一个后台</h2>
        <ul class="login-aside__list">
          <li><AppIcon name="check" :size="15" /> 多商户证书加密托管，到期自动提醒</li>
          <li><AppIcon name="check" :size="15" /> 订单状态时间线可溯源，逐笔金额拆解</li>
          <li><AppIcon name="check" :size="15" /> 大额退款双人复核，操作全量留痕</li>
          <li><AppIcon name="check" :size="15" /> D01~D07 差异工作台，报告可下载</li>
        </ul>
        <p class="login-aside__foot">只做展示与交互，安全判断永远在后端</p>
      </div>
    </div>

    <div class="login-panel">
      <div class="login-card">
        <h1 class="login-card__title">{{ step === 'password' ? '账号登录' : '两步验证' }}</h1>
        <p class="login-card__desc">
          {{
            step === 'password'
              ? '请使用后台账号登录，连续失败会锁定账号。'
              : '请输入认证器 App 中的 6 位动态码完成验证。'
          }}
        </p>

        <el-alert
          v-if="errorMessage"
          class="login-card__alert"
          :title="errorMessage"
          type="error"
          show-icon
          :closable="false"
        />

        <el-form
          v-if="step === 'password'"
          ref="formRef"
          :model="form"
          :rules="rules"
          label-position="top"
          size="large"
          @submit.prevent="onSubmitPassword"
        >
          <el-form-item label="账号" prop="username">
            <el-input
              v-model="form.username"
              placeholder="请输入账号"
              autocomplete="username"
              :prefix-icon="undefined"
              clearable
            >
              <template #prefix><AppIcon name="user" :size="15" /></template>
            </el-input>
          </el-form-item>
          <el-form-item label="密码" prop="password">
            <el-input
              v-model="form.password"
              type="password"
              placeholder="请输入密码"
              autocomplete="current-password"
              show-password
              @keyup.enter="onSubmitPassword"
            >
              <template #prefix><AppIcon name="lock" :size="15" /></template>
            </el-input>
          </el-form-item>
          <el-button
            class="login-card__submit"
            type="primary"
            size="large"
            :loading="loading"
            @click="onSubmitPassword"
          >
            登录
          </el-button>
        </el-form>

        <el-form v-else size="large" @submit.prevent="onSubmitMfa">
          <el-form-item label="动态验证码">
            <el-input
              v-model="mfaCode"
              maxlength="6"
              placeholder="6 位数字"
              class="login-card__code"
              autocomplete="one-time-code"
              @keyup.enter="onSubmitMfa"
            />
          </el-form-item>
          <el-button
            class="login-card__submit"
            type="primary"
            size="large"
            :loading="loading"
            @click="onSubmitMfa"
          >
            验证并登录
          </el-button>
          <el-button class="login-card__back" link @click="backToPassword">返回重新输入账号</el-button>
        </el-form>

        <div v-if="mockEnabled" class="login-card__demo">
          <div class="login-card__demo-title">演示账号（Mock 模式）</div>
          <div class="login-card__demo-row" v-for="account in demoAccounts" :key="account.username">
            <code>{{ account.username }}</code>
            <span class="text-secondary">/ demo123456</span>
            <el-button link size="small" @click="fillDemo(account.username)">填入</el-button>
            <span class="text-secondary">{{ account.note }}</span>
          </div>
        </div>
      </div>

      <p class="login-panel__foot">
        访问令牌仅保存在内存中，刷新页面需重新验证；所有操作均记录审计日志。
      </p>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import AppIcon from '@/components/AppIcon.vue'
import { useAuthStore } from '@/stores/auth'
import { ApiError } from '@/api/http'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const mockEnabled = import.meta.env.VITE_USE_MOCK === 'true'

const demoAccounts = [
  { username: 'admin', note: '超级管理员（动态码 123456）' },
  { username: 'finance01', note: '财务，可复核退款' },
  { username: 'auditor03', note: '审计，只读（动态码 123456）' },
  { username: 'newbie', note: '新人，登录后强制改密' },
]

const step = ref<'password' | 'mfa'>('password')
const loading = ref(false)
const errorMessage = ref('')
const mfaCode = ref('')
const formRef = ref<FormInstance>()

const form = reactive({ username: '', password: '' })

const rules: FormRules<typeof form> = {
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, message: '密码至少 6 位', trigger: 'blur' },
  ],
}

const redirectTarget = computed(() => {
  const target = route.query.redirect
  return typeof target === 'string' && target.startsWith('/') ? target : '/'
})

function describeError(error: unknown): string {
  if (error instanceof ApiError) return error.message
  if (error instanceof Error) return error.message
  return '登录失败，请稍后重试'
}

async function onSubmitPassword(): Promise<void> {
  errorMessage.value = ''
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  loading.value = true
  try {
    const result = await auth.login(form.username, form.password)
    if (result.requiresMfa) {
      step.value = 'mfa'
      mfaCode.value = ''
      return
    }
    if (auth.mustChangePassword) {
      ElMessage.warning('首次登录需先修改密码')
      await router.replace({ name: 'change-password' })
      return
    }
    ElMessage.success('登录成功')
    await router.replace(redirectTarget.value)
  } catch (error) {
    errorMessage.value = describeError(error)
  } finally {
    loading.value = false
  }
}

async function onSubmitMfa(): Promise<void> {
  errorMessage.value = ''
  if (!/^\d{6}$/.test(mfaCode.value)) {
    errorMessage.value = '请输入 6 位数字动态码'
    return
  }
  loading.value = true
  try {
    await auth.verifyMfa(mfaCode.value)
    if (auth.mustChangePassword) {
      ElMessage.warning('首次登录需先修改密码')
      await router.replace({ name: 'change-password' })
      return
    }
    ElMessage.success('验证通过，登录成功')
    await router.replace(redirectTarget.value)
  } catch (error) {
    errorMessage.value = describeError(error)
  } finally {
    loading.value = false
  }
}

function backToPassword(): void {
  step.value = 'password'
  mfaCode.value = ''
  errorMessage.value = ''
  auth.pendingChallenge = null
}

function fillDemo(username: string): void {
  form.username = username
  form.password = 'demo123456'
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  background: #f4f6fa;
}

.login-aside {
  flex: 1 1 52%;
  background: linear-gradient(150deg, #15202b 0%, #1b2431 55%, #0f3d2a 100%);
  color: #fff;
  display: flex;
  align-items: center;
  padding: 48px;
}

.login-aside__inner {
  max-width: 460px;
}

.login-aside__brand {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 15px;
  font-weight: 500;
  margin-bottom: 32px;
}

.login-aside__logo {
  width: 32px;
  height: 32px;
  border-radius: 9px;
  background: var(--el-color-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
}

.login-aside h2 {
  font-size: 26px;
  line-height: 1.45;
  margin: 0 0 24px;
  font-weight: 600;
}

.login-aside__list {
  list-style: none;
  padding: 0;
  margin: 0 0 32px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  color: #c9d4e2;
  font-size: 13.5px;
}

.login-aside__list li {
  display: flex;
  align-items: center;
  gap: 8px;
}

.login-aside__list :deep(.app-icon) {
  color: var(--el-color-primary);
}

.login-aside__foot {
  font-size: 12px;
  color: #7b8698;
  margin: 0;
}

.login-panel {
  flex: 1 1 48%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 40px 24px;
  gap: 18px;
}

.login-card {
  width: 100%;
  max-width: 380px;
  background: #fff;
  border-radius: 14px;
  padding: 32px 30px 26px;
  box-shadow: 0 12px 32px rgba(16, 24, 40, 0.08);
}

.login-card__title {
  margin: 0 0 6px;
  font-size: 22px;
  font-weight: 600;
}

.login-card__desc {
  margin: 0 0 20px;
  font-size: 13px;
  color: var(--wxmc-text-secondary);
  line-height: 1.6;
}

.login-card__alert {
  margin-bottom: 14px;
}

.login-card__submit {
  width: 100%;
  margin-top: 4px;
}

.login-card__back {
  width: 100%;
  margin-top: 10px;
  font-size: 13px;
}

.login-card__code :deep(input) {
  letter-spacing: 8px;
  font-family: var(--wxmc-mono);
  font-size: 18px;
}

.login-card__demo {
  margin-top: 22px;
  border-top: 1px dashed var(--wxmc-border);
  padding-top: 14px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.login-card__demo-title {
  font-size: 12px;
  color: var(--wxmc-text-secondary);
}

.login-card__demo-row {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  flex-wrap: wrap;
}

.login-card__demo-row code {
  background: #f1f5f9;
  border-radius: 4px;
  padding: 1px 5px;
  font-family: var(--wxmc-mono);
}

.login-panel__foot {
  max-width: 380px;
  font-size: 12px;
  color: #94a3b8;
  line-height: 1.6;
  text-align: center;
  margin: 0;
}

@media (max-width: 960px) {
  .login-aside {
    display: none;
  }
}
</style>
