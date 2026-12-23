// 仅在专属联调目录构建孪生前端副本，保留原仓库的演示入口。
import { cpSync, readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { homedir } from 'node:os';
import { fileURLToPath, pathToFileURL } from 'node:url';
const joint = join(homedir(), '.project-b', 'joint-local');
const root = join(joint, 'twin');
const deps = join(joint, 'node_modules');
const src = fileURLToPath(new URL('../../DTS/apps/admin/', import.meta.url));
const { dts } = JSON.parse(readFileSync(join(joint, 'local.json'), 'utf8'));
const { createServer } = await import(pathToFileURL(join(deps, 'vite/dist/node/index.js')));
const { default: vue } = await import(pathToFileURL(join(deps, '@vitejs/plugin-vue/dist/index.mjs')));
mkdirSync(root, { recursive: true });
cpSync(join(src, 'src'), join(root, 'src'), { recursive: true });
const home = join(root, 'src/views/HomeView.vue');
const original = readFileSync(home, 'utf8').replace(/\r/g, '');
const start = original.indexOf('<div class="phase6-section">\n          <div class="data-title">作业进度');
const end = original.indexOf('<div class="phase6-section personnel-summary">', start);
if (start === -1 || end === -1) throw Error('孪生页面已变更，请核对作业进度组件');
cpSync(new URL('./twin-operations.vue', import.meta.url), join(root, 'src/views/ProcessOperations.vue'));
writeFileSync(
  home,
  (original.slice(0, start) + '<ProcessOperations/>\n' + original.slice(end)).replace(
    '<script setup lang="ts">',
    '<script setup lang="ts">\nimport ProcessOperations from "./ProcessOperations.vue"',
  ),
);
writeFileSync(
  join(root, 'index.html'),
  '<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><title>数字孪生 · 工艺联调</title><script>window.CESIUM_BASE_URL="/cesium/"</script></head><body style="margin:0"><div id="app"></div><script type="module" src="/src/main.ts"></script></body></html>',
);
const vite = await createServer({
  root,
  configFile: false,
  envFile: false,
  plugins: [vue()],
  publicDir: join(src, 'public'),
  resolve: {
    alias: [
      { find: /^cesium$/, replacement: join(deps, 'cesium/Build/Cesium/index.js') },
      { find: '@', replacement: join(root, 'src') },
    ],
  },
  server: {
    host: '127.0.0.1',
    port: 5193,
    strictPort: true,
    fs: { allow: [root, deps, join(src, 'public')] },
    proxy: {
      '^/api/v1/process/(plans|executions)$': {
        target: 'http://127.0.0.1:5182',
        changeOrigin: true,
        headers: { authorization: 'Bearer ' + dts },
      },
    },
  },
});
await vite.listen();
vite.printUrls();
