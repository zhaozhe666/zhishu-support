import { createApp } from 'vue'
import App from './App.vue'
import { clearPageSession, restoreSession } from './auth'
import { router } from './router'
import './style.css'

void restoreSession()
const app = createApp(App).use(router)
app.mount('#app')

// 历史快照可能比渲染它的会话活得更久：丢弃快照并重新加载，避免展示旧身份的数据。
window.addEventListener('pagehide', event => {
  if (event.persisted) {
    app.unmount()
    clearPageSession()
  }
})
window.addEventListener('pageshow', event => {
  if (event.persisted) window.location.reload()
})
