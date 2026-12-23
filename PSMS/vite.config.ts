import { processService } from './scripts/process-service';
import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';
import { loadEnv } from 'vite';
import { aiDevPlugin, localAiPort, railwayDevPlugin } from './scripts/railway-dev-plugin';

export default defineConfig(({ command, isPreview, mode }) => {
  // 工艺演示复用工单咨询服务，铁路运行台仍由生产调度单独启动。
  const dispatchServices = mode !== 'process';
  const localDemo = command === 'serve' && !isPreview && loadEnv(mode, process.cwd(), 'VITE_').VITE_PSMS_REAL_API !== 'true';
  return {
  base: command === 'build' || isPreview ? '/production-dispatch/' : '/',
  // pnpm may link dependencies from both the repository and PSMS workspaces.
  resolve: { dedupe: ['react', 'react-dom'] },
  server: { proxy: { ...(localDemo ? { '/api/ai': `http://127.0.0.1:${localAiPort}` } : {}),
    '/api/railway': 'http://127.0.0.1:3101', '/api': 'http://127.0.0.1:3100' } },
  preview: { proxy: { '/api/railway': 'http://127.0.0.1:3101', '/api': 'http://127.0.0.1:3100' } },
  plugins: [react(), (localDemo || (isPreview && loadEnv(mode, process.cwd(), 'VITE_').VITE_PSMS_REAL_API !== 'true')) && processService(), railwayDevPlugin(localDemo && dispatchServices), aiDevPlugin(localDemo)],
  test: {
    include: ['src/**/*.test.{ts,tsx}'],
    environment: 'jsdom',
    setupFiles: './src/test/setup.ts',
    css: true,
    testTimeout: 30_000,
  },
  };
});
