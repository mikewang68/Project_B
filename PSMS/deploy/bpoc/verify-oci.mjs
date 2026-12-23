import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
const [root, image, base] = process.argv.slice(2);
function blob({digest, size}) {
  assert.match(digest, /^sha256:[a-f0-9]{64}$/);
  const data = readFileSync(join(root, 'blobs', 'sha256', digest.slice(7)));
  assert.equal(data.length, size);
  assert.equal('sha256:' + createHash('sha256').update(data).digest('hex'), digest);
  return data;
}
const { manifests } = JSON.parse(readFileSync(join(root, 'index.json')));
assert.equal(manifests.length, 1);
const ref = manifests[0];
const { config, layers } = JSON.parse(blob(ref));
const meta = JSON.parse(blob(config));
assert.equal(meta.os, 'linux');
assert.equal(meta.architecture, 'amd64');
assert.equal(meta.config.User, '10001:10001');
assert.deepEqual(meta.config.Entrypoint, ['node', '/opt/psms/server.mjs']);
assert(layers.length > 0);
for (const layer of layers) blob(layer);
const result = { image, base, manifest: ref.digest, tag: 'release-' + ref.digest.slice(7, 23),
  config: config.digest, layers: layers.map(l => l.digest), verifiedAt: new Date().toISOString(),
  source: JSON.parse(readFileSync('source.json')), published: false };
writeFileSync('receipt.json', JSON.stringify(result, null, 2) + '\n', { flag: 'wx' });
console.log('PASS local OCI export', ref.digest);
