import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath } from 'node:url'
import { configuredApiOrigin } from '../shared/api-origin.mjs'

export default defineConfig(({ mode }) => {
  const origin = configuredApiOrigin(loadEnv(mode, process.cwd(), 'TICKET_').TICKET_API_ORIGIN)
  const proxy = { '/api/': { target: origin, changeOrigin: true } }

  return {
    plugins: [vue()],
    define: { __TICKET_API_ORIGIN__: JSON.stringify(origin) },
    server: {
      host: '127.0.0.1', port: 5173, strictPort: true, proxy,
      fs: { allow: [fileURLToPath(new URL('.', import.meta.url)), fileURLToPath(new URL('../shared/', import.meta.url))] },
    },
    preview: { host: '127.0.0.1', strictPort: true, proxy },
    build: { outDir: '../草稿/admin-web-build', emptyOutDir: false },
  }
})
