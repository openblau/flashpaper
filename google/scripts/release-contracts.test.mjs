import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

test('central cloud storage stays upload-locked and unused legacy resources stay absent', async () => {
  const [terraform, indexes, storageRules, schema] = await Promise.all([
    readFile(new URL('../cloud/terraform/main.tf', import.meta.url), 'utf8'),
    readFile(new URL('../cloud/firestore.indexes.json', import.meta.url), 'utf8'),
    readFile(new URL('../cloud/storage.rules', import.meta.url), 'utf8'),
    readFile(new URL('../core/cloud/src/main/kotlin/com/joeblau/flashpaper/core/cloud/CloudSchemaAndErrors.kt', import.meta.url), 'utf8'),
  ]);
  assert.match(schema, /fun messageAssetStoragePath[\s\S]*?"groups\/\$groupId\/messages\/\$messageId\/\$part\.dat"/);
  assert.match(schema, /fun videoEnvelopeStoragePath[\s\S]*?"groups\/\$groupId\/videoEnvelopes\/\$envelopeId\.bin"/);
  assert.doesNotMatch(terraform, /resource\s+"google_storage_bucket"\s+"(avatars|envelopes)"/);
  assert.doesNotMatch(terraform, /streamTickets/);
  assert.doesNotMatch(indexes, /streamTickets/);
  assert.match(terraform, /resource\s+"google_firestore_field"\s+"video_envelopes_expiry"/);
  assert.doesNotMatch(storageRules, /allow\s+(create|update|write)\s*:\s*if\s+(?!false\b)/);
});
