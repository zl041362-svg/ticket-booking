import { fileURLToPath } from 'node:url'
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { configuredApiOrigin } from '../shared/api-origin.mjs'

const appDir = fileURLToPath(new URL('.', import.meta.url))

export default defineConfig(({ mode }) => {
  const { TICKET_API_ORIGIN } = loadEnv(mode, appDir, 'TICKET_')
  const proxy = { '/api/': { target: configuredApiOrigin(TICKET_API_ORIGIN), changeOrigin: true } }

  return {
    plugins: [vue()],
    server: {
      host: '127.0.0.1',
      port: 5174,
      strictPort: true,
      proxy,
      fs: { allow: [appDir, fileURLToPath(new URL('../shared/', import.meta.url))] },
    },
    preview: { host: '127.0.0.1', port: 4179, strictPort: true, proxy },
    build: { outDir: '../草稿/tourist-web-build', emptyOutDir: false },
  }
})
