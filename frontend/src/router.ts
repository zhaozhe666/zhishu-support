import { createRouter, createWebHistory, type RouteLocationNormalized } from 'vue-router'
import { defaultPath, initialSessionReady, session, ticketEntries } from '@/auth'
import { getDraft } from '@/composables/useTicketDrafts'
import AssistantView from '@/views/AssistantView.vue'
import AuditLogsView from '@/views/AuditLogsView.vue'
import KnowledgeView from '@/views/KnowledgeView.vue'
import LoginView from '@/views/LoginView.vue'
import TicketCreateView from '@/views/TicketCreateView.vue'
import TicketDetailView from '@/views/TicketDetailView.vue'
import TicketListView from '@/views/TicketListView.vue'
import UsersView from '@/views/UsersView.vue'

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: LoginView },
    { path: '/assistant', name: 'assistant', component: AssistantView, meta: { role: 'CUSTOMER' } },
    { path: '/tickets/new/:key(\\d+)', name: 'ticket-create', component: TicketCreateView, meta: { role: 'CUSTOMER' } },
    { path: '/knowledge', name: 'knowledge', component: KnowledgeView, meta: { role: 'ADMIN' } },
    { path: '/admin/users', name: 'admin-users', component: UsersView, meta: { role: 'ADMIN' } },
    { path: '/admin/audit-logs', name: 'admin-audit', component: AuditLogsView, meta: { role: 'ADMIN' } },
    ...ticketEntries.flatMap(entry => [
      {
        path: entry.path, name: `tickets-${entry.role.toLowerCase()}`, component: TicketListView,
        props: { entry }, meta: { role: entry.role },
      },
      {
        path: `${entry.path}/:id(\\d+)`, name: `ticket-${entry.role.toLowerCase()}`, component: TicketDetailView,
        props: (route: RouteLocationNormalized) => ({ id: String(route.params.id), entry }),
        meta: { role: entry.role },
      },
    ]),
    { path: '/', redirect: () => defaultPath() ?? '/login' },
    { path: '/:pathMatch(.*)*', redirect: () => defaultPath() ?? '/login' },
  ],
})

router.beforeEach(async to => {
  await initialSessionReady
  if (to.path === '/login') return session.value ? (defaultPath() ?? '/login') : true
  if (!session.value) {
    return { path: '/login', query: to.path === '/' ? {} : { next: to.fullPath } }
  }
  const required = to.meta.role
  if (required && !session.value.user.roles.includes(String(required))) return defaultPath() ?? '/login'
  // 建单草稿只存在于当前页面的内存中，直接访问地址时回到列表。
  if (to.name === 'ticket-create' && !getDraft(Number(to.params.key))) return '/tickets'
  return true
})
