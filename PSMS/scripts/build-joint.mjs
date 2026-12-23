import { build } from 'vite';
import react from '@vitejs/plugin-react';
import { rolldown } from 'rolldown';
import { copyFile, mkdtemp } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(new URL('./', import.meta.url));
const directory = await mkdtemp(join(tmpdir(), 'psms-node6-'));
await build({
  root: join(here, 'joint-web'),
  configFile: false,
  envFile: false,
  publicDir: false,
  base: '/',
  plugins: [react()],
  define: { 'import.meta.env.VITE_PSMS_REAL_API': 'false' },
  resolve: {
    dedupe: ['react', 'react-dom'],
    // 共享外框的调度菜单会动态加载旧调度页面。独立工艺入口仅使用工艺八项菜单。
    alias: [{ find: /^\.\.\/app\/routeCatalog$/, replacement: join(here, 'joint-web/no-dispatch.mjs') }],
  },
  build: { outDir: join(directory, 'web'), emptyOutDir: false },
  logLevel: 'error',
});
const bundle = await rolldown({ input: join(here, 'joint-server.mjs'), platform: 'node' });
try {
  await bundle.write({ file: join(directory, 'server.mjs'), format: 'esm' });
} finally {
  await bundle.close();
}
for (const [from, to] of [
  ['wms-node6.example.json', 'wms-node6.example.json'],
  ['scs.example.json', 'scs.example.json'],
  ['../../docs/工艺系统-公共服务器部署说明-20261222.md', 'README.md'],
]) {
  await copyFile(join(here, from), join(directory, to));
}
console.log(directory);
