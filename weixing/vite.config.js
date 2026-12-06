import { defineConfig, loadEnv } from 'vite'
import uni from '@dcloudio/vite-plugin-uni'
import { configuredApiOrigin } from '../shared/api-origin.mjs'

export default defineConfig(({ mode }) => {
  const origin = configuredApiOrigin(loadEnv(mode, process.cwd(), 'TICKET_').TICKET_API_ORIGIN)
  return { plugins: [uni()], define: { __TICKET_API_ORIGIN__: JSON.stringify(origin) } }
})
