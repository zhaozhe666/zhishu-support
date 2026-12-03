import { createRouter, createWebHistory, type RouteLocationNormalized } from 'vue-router'
import { allowedEntries, initialSessionReady, session, ticketEntries } from './auth'
import LoginPage from './LoginPage.vue'
import KnowledgeDocuments from './knowledge/KnowledgeDocuments.vue'
import CustomerAssistant from './CustomerAssistant.vue'
import TicketList from './tickets/TicketList.vue'
import TicketForm from './tickets/TicketForm.vue'
import TicketDetail from './tickets/TicketDetail.vue'
import { drafts } from './tickets/drafts'

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: LoginPage },
    { path: '/assistant', component: CustomerAssistant },
    { path: '/knowledge', component: KnowledgeDocuments, meta: { role: 'ADMIN' } },
    { path: '/tickets/new/:key(\\d+)', name: 'ticket-form', component: TicketForm, meta: { role: 'CUSTOMER' } },
    ...ticketEntries.flatMap(entry => [
      { path: entry.path, component: TicketList, props: { entry }, meta: { role: entry.role } },
      { path: entry.path + '/:id(\\d+)', component: TicketDetail,
        props: (route: RouteLocationNormalized) => ({ id: route.params.id, entry }), meta: { role: entry.role } },
    ]),
    { path: '/:pathMatch(.*)*', redirect: '/login' },
  ],
})

router.beforeEach(async to => {
  await initialSessionReady
  if (!session.value) return to.path === '/login' || {
    path: '/login', query: to.path === '/' ? {} : { next: to.fullPath },
  }
  const available = allowedEntries()
  if (to.meta.role && session.value.user.roles.includes(String(to.meta.role))) {
    if (to.name === 'ticket-form' && !drafts.has(Number(to.params.key))) return '/tickets'
    return true
  }
  return available.some(entry => entry.path === to.path) || available[0].path
})
