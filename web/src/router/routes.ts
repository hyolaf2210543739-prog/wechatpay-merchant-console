/**
 * 路由表。
 *
 * - 全部业务页面懒加载（企划书 12.7）；
 * - meta.permission 用**后端同款权限码**（order:read / merchant:manage / …），
 *   避免"菜单能点但接口 403"；
 * - meta.menu 决定侧边栏展示。
 */
import type { RouteRecordRaw } from 'vue-router'

declare module 'vue-router' {
  interface RouteMeta {
    title: string
    /** 访问所需权限点（与后端 Permission.code 一致） */
    permission?: string
    /** 无需登录即可访问 */
    public?: boolean
    /** 强制改密期间是否放行 */
    allowWhenMustChangePassword?: boolean
    menu?: boolean
    icon?: string
    activeMenu?: string
  }
}

export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/login/LoginView.vue'),
    meta: { title: '登录', public: true },
  },
  {
    path: '/change-password',
    name: 'change-password',
    component: () => import('@/views/system/ChangePasswordView.vue'),
    meta: { title: '修改密码', allowWhenMustChangePassword: true, public: true },
  },
  {
    path: '/',
    component: () => import('@/layouts/BasicLayout.vue'),
    children: [
      {
        path: '',
        name: 'dashboard',
        component: () => import('@/views/dashboard/DashboardView.vue'),
        meta: { title: '仪表盘', menu: true, icon: 'dashboard', permission: 'report:read' },
      },
      {
        path: 'merchants',
        name: 'merchants',
        component: () => import('@/views/merchants/MerchantListView.vue'),
        meta: { title: '商户管理', menu: true, icon: 'merchant', permission: 'merchant:read' },
      },
      {
        path: 'merchants/:id',
        name: 'merchant-detail',
        component: () => import('@/views/merchants/MerchantDetailView.vue'),
        meta: { title: '商户详情', permission: 'merchant:read', activeMenu: '/merchants' },
      },
      {
        path: 'orders',
        name: 'orders',
        component: () => import('@/views/orders/OrderListView.vue'),
        meta: { title: '订单中心', menu: true, icon: 'order', permission: 'order:read' },
      },
      {
        path: 'orders/:outTradeNo',
        name: 'order-detail',
        component: () => import('@/views/orders/OrderDetailView.vue'),
        meta: { title: '订单详情', permission: 'order:read', activeMenu: '/orders' },
      },
      {
        path: 'refunds',
        name: 'refunds',
        component: () => import('@/views/refunds/RefundListView.vue'),
        meta: { title: '退款管理', menu: true, icon: 'refund', permission: 'order:read' },
      },
      {
        path: 'reconcile',
        name: 'reconcile',
        component: () => import('@/views/reconcile/ReconcileListView.vue'),
        meta: { title: '对账中心', menu: true, icon: 'reconcile', permission: 'reconcile:read' },
      },
      {
        path: 'reconcile/:batchId',
        name: 'reconcile-detail',
        component: () => import('@/views/reconcile/ReconcileDetailView.vue'),
        meta: { title: '差异工作台', permission: 'reconcile:read', activeMenu: '/reconcile' },
      },
      {
        path: 'reports',
        name: 'reports',
        component: () => import('@/views/reports/ReportView.vue'),
        meta: { title: '报表中心', menu: true, icon: 'report', permission: 'report:read' },
      },
      {
        path: 'users',
        name: 'users',
        component: () => import('@/views/users/UserListView.vue'),
        meta: { title: '用户管理', menu: true, icon: 'user', permission: 'user:manage' },
      },
      {
        path: 'roles',
        name: 'roles',
        component: () => import('@/views/roles/RoleListView.vue'),
        meta: { title: '角色与权限', menu: true, icon: 'role', permission: 'role:manage' },
      },
      {
        path: 'audit',
        name: 'audit',
        component: () => import('@/views/audit/AuditLogView.vue'),
        meta: { title: '审计日志', menu: true, icon: 'audit', permission: 'audit:read' },
      },
      {
        path: 'system',
        name: 'system',
        component: () => import('@/views/system/SystemHealthView.vue'),
        meta: { title: '系统状态', menu: true, icon: 'system', permission: 'config:manage' },
      },
      {
        path: 'profile',
        name: 'profile',
        component: () => import('@/views/system/ProfileView.vue'),
        meta: { title: '个人设置' },
      },
      {
        path: '403',
        name: 'forbidden',
        component: () => import('@/views/error/ForbiddenView.vue'),
        meta: { title: '无权限' },
      },
      {
        path: '404',
        name: 'not-found',
        component: () => import('@/views/error/NotFoundView.vue'),
        meta: { title: '页面不存在' },
      },
    ],
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/404',
  },
]

/** 侧边栏菜单（按权限过滤后渲染），权限码与后端一致 */
export interface MenuItem {
  path: string
  title: string
  icon: string
  permission: string
}

export const MENU_ITEMS: MenuItem[] = [
  { path: '/', title: '仪表盘', icon: 'dashboard', permission: 'report:read' },
  { path: '/merchants', title: '商户管理', icon: 'merchant', permission: 'merchant:read' },
  { path: '/orders', title: '订单中心', icon: 'order', permission: 'order:read' },
  { path: '/refunds', title: '退款管理', icon: 'refund', permission: 'order:read' },
  { path: '/reconcile', title: '对账中心', icon: 'reconcile', permission: 'reconcile:read' },
  { path: '/reports', title: '报表中心', icon: 'report', permission: 'report:read' },
  { path: '/users', title: '用户管理', icon: 'user', permission: 'user:manage' },
  { path: '/roles', title: '角色与权限', icon: 'role', permission: 'role:manage' },
  { path: '/audit', title: '审计日志', icon: 'audit', permission: 'audit:read' },
  { path: '/system', title: '系统状态', icon: 'system', permission: 'config:manage' },
]
