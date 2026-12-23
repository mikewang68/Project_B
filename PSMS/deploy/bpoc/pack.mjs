// Build a source kit, never read .env, backend credentials or the development database.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { tmpdir } from 'node:os';

const here = dirname(fileURLToPath(import.meta.url));
const project = resolve(here, '../..');
const input = process.argv.slice(2);
if (input.length !== 2) throw Error('Usage: node pack.mjs <isolated pnpm store archive> <new .tgz>');
const [store, output] = input.map(s => resolve(s));
if (existsSync(output) || !output.endsWith('.tgz')) throw Error('Choose a new .tgz path');
const root = mkdtempSync(join(tmpdir(), 'psms-bn2-kit-'));
const digest = data => createHash('sha256').update(data).digest('hex');
const files = new Set();
function put(name, source, unix = false) {
  if (files.has(name) || !lstatSync(source).isFile()) throw Error(name);
  files.add(name);
  const dest = join(root, name);
  mkdirSync(dirname(dest), {recursive: true});
  if (unix) writeFileSync(dest, readFileSync(source, 'utf8').replaceAll('\r\n', '\n'));
  else copyFileSync(source, dest);
}
for (const f of readFileSync(join(here, 'inputs.txt'), 'utf8').trim().split(/\r?\n/)) {
  if (!/^(src|scripts|docs)\/[\w./-]+\.(ts|tsx|mjs|html|css|json)$/.test(f) && f !== 'tsconfig.json') throw Error(f);
  if (f.includes('..') || f.includes('/.')) throw Error(f);
  put('PSMS/' + f, join(project, f));
}
for (const f of ['package.json','pnpm-lock.yaml','pnpm-workspace.yaml']) put('PSMS/' + f, join(here,'offline',f));
for (const f of ['Containerfile','build.sh','smoke.mjs','verify-oci.mjs','README.md']) put(f, join(here,f), true);
const guide = 'docs/工艺系统-公共服务器部署说明-20261222.md';
put(guide, join(project, '..', guide));
for (const f of files) {
  const body = readFileSync(join(root, f), 'utf8');
  if (/BEGIN [A-Z ]*PRIVATE KEY|sk-[a-zA-Z0-9]{28,}/.test(body) || (f.startsWith('PSMS/') && /rocketmq/i.test(body))) throw Error(f);
}
const sample = JSON.parse(readFileSync(join(root, 'PSMS/scripts/wms-node6.example.json')));
if (sample.send || sample.receive) throw Error('WMS credentials must be blank');
const sums = () => [...files].sort().map(f => digest(readFileSync(join(root, f))) + '  ' + f + '\n').join('');
const git = (...args) => execFileSync('git', args, {cwd: project, encoding: 'utf8'}).trim();
const meta = {
  baseCommit: git('rev-parse', 'HEAD'),
  worktreeChanges: Boolean(git('status','--porcelain','--','.', '../' + guide)),
  inputManifestSha256: digest(sums()),
  purpose: 'offline-build-rehearsal-only',
  createdAt: new Date().toISOString(),
};
writeFileSync(join(root, 'source.json'), JSON.stringify(meta, null, 2) + '\n');
files.add('source.json');
put('pnpm-store.tgz', store);
writeFileSync(join(root, 'SHA256SUMS'), sums());
execFileSync('tar', ['--format=pax','-czf',output,'-C',root,'.'], {stdio:'inherit'});
console.log(output, digest(readFileSync(output)), meta);
