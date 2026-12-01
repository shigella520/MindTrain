import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import { onUnauthorized } from './services/core'
import './styles/tokens.css'
import './styles/base.css'

// A rejected token is cleared by the API client; send the user to settings once (no loop when already there).
onUnauthorized(() => {
  if (router.currentRoute.value.name !== 'settings') void router.push({ name: 'settings' })
})

createApp(App).use(createPinia()).use(router).mount('#app')
