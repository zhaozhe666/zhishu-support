import { createApp } from 'vue'
import App from './App.vue'
import { clearPageSession, restoreSession } from './auth'
import { router } from './router'
import './style.css'

void restoreSession()
const app = createApp(App).use(router)
app.mount('#app')

// A history snapshot can outlive the session that rendered it.
window.addEventListener('pagehide', event => {
  if (event.persisted) {
    app.unmount()
    clearPageSession()
  }
})
window.addEventListener('pageshow', event => {
  if (event.persisted) window.location.reload()
})
