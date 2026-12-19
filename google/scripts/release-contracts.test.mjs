import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

test('storage retention matches message .dat objects and excludes video envelopes', async () => {
  const [terraform, schema] = await Promise.all([
    readFile(new URL('../cloud/terraform/main.tf', import.meta.url), 'utf8'),
    readFile(new URL('../core/cloud/src/main/kotlin/com/joeblau/flashpaper/core/cloud/CloudSchemaAndErrors.kt', import.meta.url), 'utf8'),
  ]);
  assert.match(schema, /fun messageAssetStoragePath[\s\S]*?"groups\/\$groupId\/messages\/\$messageId\/\$part\.dat"/);
  assert.match(schema, /fun videoEnvelopeStoragePath[\s\S]*?"groups\/\$groupId\/videoEnvelopes\/\$envelopeId\.bin"/);
  assert.match(terraform, /age\s+= var\.orphaned_envelope_retention_days\s+matches_prefix = \["groups\/"\]\s+matches_suffix = \["\.dat"\]/);
});
