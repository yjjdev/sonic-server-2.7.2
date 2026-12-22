/**
 * 门户地址：本平台从门户 SSO 免登进入，退出/会话过期后统一回到门户入口。
 * 本地联调为 http://localhost:5173；生产在构建期用 VITE_PORTAL_BASE_URL 注入。
 */
const PORTAL_BASE_URL = (
  import.meta.env.VITE_PORTAL_BASE_URL || 'http://localhost:5173'
).replace(/\/$/, '');

/** 返回门户首页：只回门户、保留登录态，用户可从卡片重新免登进入。 */
export function goToPortal() {
  window.location.href = `${PORTAL_BASE_URL}/`;
}

/**
 * 全局登出（与 UI 自动化 / 压测平台一致）：所有平台「退出」都走门户的
 * /api/auth/logout，清掉门户飞书会话后回到门户未登录页。
 */
export function logoutPortal() {
  window.location.href = `${PORTAL_BASE_URL}/api/auth/logout`;
}
