import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
// Bundle the icon fonts locally instead of loading a version-less third-party script from a CDN.
import '@phosphor-icons/web/regular'
import '@phosphor-icons/web/fill'
import '@phosphor-icons/web/bold'
import './styles/glass.css'

const app = createApp(App)
app.use(createPinia())
app.use(router)
app.mount('#app')
