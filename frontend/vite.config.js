import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const dependencyChunks = {
  'maplibre-gl': 'maplibre',
  echarts: 'echarts',
  zrender: 'echarts',
  'chart.js': 'charts',
  'vue-chartjs': 'charts',
  'element-plus': 'element-plus',
  '@element-plus/icons-vue': 'ep-icons',
  vue: 'vendor',
  pinia: 'vendor',
  axios: 'vendor',
  '@stomp/stompjs': 'vendor',
  'sockjs-client': 'vendor',
}

function manualChunks(id) {
  const parts = id.replaceAll('\\', '/').split('/node_modules/')
  if (parts.length === 1) return
  const [scope, name] = parts.at(-1).split('/')
  if (scope === '@vue') return 'vendor'
  return dependencyChunks[scope.startsWith('@') ? scope + '/' + name : scope]
}

export default defineConfig({
  plugins: [vue()],
  build: {
    // MapLibre ships a single precompiled renderer.
    chunkSizeWarningLimit: 900,
    rollupOptions: { output: { manualChunks, onlyExplicitManualChunks: true } },
  },
  server: {
    proxy: {
      '/api': 'http://127.0.0.1:8080',
      '/ws': { target: 'ws://127.0.0.1:8080', ws: true },
    },
  },
})
