<template>
  <div class="change-password">
    <div class="cp-card">
      <h1 class="cp-card__title">{{ forced ? '请先修改初始密码' : '修改密码' }}</h1>
      <p class="cp-card__desc">
        {{
          forced
            ? '后端要求首次登录或重置密码后必须先修改密码，修改完成后才能进入后台。'
            : '修改成功后需要重新登录，所有已签发的令牌会被吊销。'
        }}
      </p>

      <el-alert
        v-if="errorMessage"
        :title="errorMessage"
        type="error"
        show-icon
        :closable="false"
        class="cp-card__alert"
      />

      <el-form ref="formRef" :model="form" :rules="rules" label-position="top" size="large">
        <el-form-item label="当前密码" prop="oldPassword">
          <el-input v-model="form.oldPassword" type="password" show-password autocomplete="current-password" />
        </el-form-item>
        <el-form-item label="新密码" prop="newPassword">
          <el-input v-model="form.newPassword" type="password" show-password autocomplete="new-password" />
        </el-form-item>
        <el-form-item label="确认新密码" prop="confirmPassword">
          <el-input v-model="form.confirmPassword" type="password" show-password autocomplete="new-password" />
        </el-form-item>
        <el-button class="cp-card__submit" type="primary" :size="'large'" :loading="saving" @click="submit">
          保存并继续
        </el-button>
        <el-button v-if="!forced" class="cp-card__back" link @click="router.back()">返回</el-button>
      </el-form>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { changePassword } from '@/api/auth'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()

/** 后端 /auth/me 或登录响应里的 mustChangePassword */
const forced = computed(() => auth.mustChangePassword)

const formRef = ref<FormInstance>()
const saving = ref(false)
const errorMessage = ref('')
const form = reactive({ oldPassword: '', newPassword: '', confirmPassword: '' })

const rules: FormRules<typeof form> = {
  oldPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 8, message: '新密码至少 8 位', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (value === form.oldPassword) callback(new Error('新密码不能与当前密码相同'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (value !== form.newPassword) callback(new Error('两次输入的新密码不一致'))
        else callback()
      },
      trigger: 'blur',
    },
  ],
}

async function submit(): Promise<void> {
  errorMessage.value = ''
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  saving.value = true
  try {
    await changePassword({ oldPassword: form.oldPassword, newPassword: form.newPassword })
    auth.clearMustChangePassword()
    ElMessage.success('密码已更新')
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    // 改密后旧令牌可能已被后端吊销，直接回登录页最稳妥
    await auth.logout()
    await router.replace({ name: 'login', query: { redirect } })
  } catch (error) {
    errorMessage.value = error instanceof ApiError ? error.message : '修改密码失败'
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.change-password {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: #f4f6fa;
  padding: 24px;
}

.cp-card {
  width: 100%;
  max-width: 420px;
  background: #fff;
  border-radius: 14px;
  padding: 32px 30px 26px;
  box-shadow: 0 12px 32px rgba(16, 24, 40, 0.08);
}

.cp-card__title {
  margin: 0 0 6px;
  font-size: 22px;
  font-weight: 600;
}

.cp-card__desc {
  margin: 0 0 20px;
  font-size: 13px;
  color: var(--wxmc-text-secondary);
  line-height: 1.7;
}

.cp-card__alert {
  margin-bottom: 14px;
}

.cp-card__submit {
  width: 100%;
}

.cp-card__back {
  width: 100%;
  margin-top: 10px;
  font-size: 13px;
}
</style>
