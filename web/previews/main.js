import { createApp } from 'vue'
import '../src/styles/tokens.css'
import '../src/styles/base.css'
import '../src/styles/components.css'
import '../src/styles/views.css'
import './style.css'
import { initPwa } from '../src/pwa'
import { installMock } from './mock'
import Preview from './Preview.vue'

document.title = 'GTNH 机器监测 · 交互设计稿'
installMock()
initPwa()
createApp(Preview).mount('#app')
