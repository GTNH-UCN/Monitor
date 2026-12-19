import { build } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { icon } from './icons.mjs'

const root = new URL('../', import.meta.url)
const result = await build({
  root: fileURLToPath(root), configFile: false,
  plugins: [vue(), {
    name: 'preview-entry',
    transformIndexHtml: {
      order: 'pre',
      handler: html => html.replace('/src/main.ts', '/previews/main.js'),
    },
  }],
  build: { write: false },
})
const files = new Map(result.output.map(file => ['/' + file.fileName, file.code ?? file.source]))
for (const path of ['manifest.webmanifest','sw.js','favicon.svg','apple-touch-icon.png',
  'icons/icon-192.png','icons/icon-512.png','icons/icon-maskable-512.png']) {
  files.set('/' + path, await readFile(new URL('public/' + path, root)))
}
const mime = {
  js: 'text/javascript', css: 'text/css', svg: 'image/svg+xml', png: 'image/png',
  webmanifest: 'application/manifest+json',
}
const port = 5181
createServer((req, res) => {
  const [path, query] = req.url.split('?')
  const match = path.match(/^\/mock-icons\/(\d{1,2})\.svg$/)
  const body = path === '/' || path === '/index.html'
    ? files.get('/index.html')
    : match ? icon(Number(match[1]), query === 'pack=modernity') : files.get(path)
  if (!body) return res.writeHead(404).end()
  const type = mime[path.split('.').at(-1)] ?? 'text/html'
  res.writeHead(200, {'Content-Type': type, 'Cache-Control': 'no-store'}).end(body)
}).listen(port, '127.0.0.1', () => console.log('http://127.0.0.1:' + port))
