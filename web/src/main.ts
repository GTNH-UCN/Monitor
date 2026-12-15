import { createApp } from 'vue'
import './styles/tokens.css'
import './styles/base.css'
import './styles/components.css'
import './styles/views.css'
import './styles/workspace.css'
import App from './App.vue'
import { initPwa } from './pwa'

initPwa()
createApp(App).mount('#app')
