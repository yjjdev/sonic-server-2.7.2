<script setup>
import { onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { useStore } from 'vuex';
import axios from '../http/axios';
import { goToPortal } from '../utils/portal';

const router = useRouter();
const store = useStore();
const loading = ref(true);
const error = ref('');

onMounted(async () => {
  const params = new URLSearchParams(window.location.hash.replace(/^#/, ''));
  const ticket = params.get('ticket');
  if (!ticket) {
    loading.value = false;
    error.value = '缺少免登票据，请从门户重新进入';
    return;
  }
  try {
    // 清掉本地可能残留的旧 SonicToken，避免携带旧凭据请求免登接口被权限过滤器拦截
    localStorage.removeItem('SonicToken');
    const resp = await axios.post('/controller/users/login/sso', { ticket });
    if (resp.code === 2000 && resp.data) {
      store.commit('clearAuth');
      store.commit('changeLogin', resp.data);
      await router.replace('/');
    } else {
      loading.value = false;
      error.value = '免登失败，请返回门户重试';
    }
  } catch (e) {
    loading.value = false;
    error.value = '免登失败，请返回门户重试';
  }
});
</script>

<template>
  <div class="sso-state">
    <div class="sso-card">
      <template v-if="loading">
        <div class="sso-title">正在免登进入平台…</div>
        <div class="sso-desc">正在校验门户票据</div>
      </template>
      <template v-else>
        <div class="sso-title">免登失败</div>
        <div class="sso-desc">{{ error }}</div>
        <button class="sso-btn" @click="goToPortal">返回门户</button>
      </template>
    </div>
  </div>
</template>

<style scoped>
.sso-state {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
  background: #f5f7fa;
}
.sso-card {
  padding: 32px 40px;
  background: #fff;
  border-radius: 8px;
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.08);
  text-align: center;
}
.sso-title {
  font-size: 18px;
  font-weight: 600;
  color: #303133;
}
.sso-desc {
  margin-top: 10px;
  font-size: 14px;
  color: #909399;
}
.sso-btn {
  margin-top: 18px;
  padding: 8px 20px;
  border: none;
  border-radius: 4px;
  background: #409eff;
  color: #fff;
  font-size: 14px;
  cursor: pointer;
}
</style>
