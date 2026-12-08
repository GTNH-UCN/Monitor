import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: 'tests/browser',
  use: { baseURL: 'http://127.0.0.1:45179', headless: true },
  webServer: {
    command: 'npm run dev -- --port 45179 --strictPort',
    url: 'http://127.0.0.1:45179',
    reuseExistingServer: false,
  },
})
