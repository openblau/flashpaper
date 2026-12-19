import assert from 'node:assert/strict';
import { test } from 'node:test';
import { readFile } from 'node:fs/promises';
import { isAllowedAppCheckId, peerPush } from '../dist/peerPush.js';

test('peerPush derives its runtime identity from the deployment environment and project', () => {
  const account = peerPush.__endpoint.serviceAccountEmail;
  const expression = account.toCEL();
  assert.match(expression, /FLASHPAPER_ENVIRONMENT/);
  assert.match(expression, /PROJECT_ID/);
  assert.doesNotMatch(expression, /flashpaper-prod-push@flashpaper-app/);
});

test('App Check IDs use production defaults and accept explicit project overrides', t => {
  const previous = process.env.ALLOWED_APP_CHECK_IDS;
  t.after(() => {
    if (previous === undefined) delete process.env.ALLOWED_APP_CHECK_IDS;
    else process.env.ALLOWED_APP_CHECK_IDS = previous;
  });
  delete process.env.ALLOWED_APP_CHECK_IDS;
  assert.equal(isAllowedAppCheckId('1:31889313846:ios:fe0d6ded759890f4270897'), true);
  assert.equal(isAllowedAppCheckId('synthetic-app'), false);
  process.env.ALLOWED_APP_CHECK_IDS = JSON.stringify(['synthetic-app']);
  assert.equal(isAllowedAppCheckId('synthetic-app'), true);
  assert.equal(isAllowedAppCheckId('1:31889313846:ios:fe0d6ded759890f4270897'), false);
  process.env.ALLOWED_APP_CHECK_IDS = '{invalid';
  assert.equal(isAllowedAppCheckId('synthetic-app'), false);
});

test('Firestore triggers run as the project-specific push identity that Terraform provisions', async () => {
  const triggers = await import('../dist/index.js');
  const names = ['onMessageCreated', 'onPublicMessageCreated', 'onVideoEnvelopeCreated',
    'onVideoReceiptCreated', 'onNestedVideoReceiptCreated', 'onGroupDeleted'];
  const expected = peerPush.__endpoint.serviceAccountEmail.toCEL();
  for (const name of names) {
    const endpoint = triggers[name].__endpoint;
    assert.ok(endpoint.eventTrigger, name);
    assert.deepEqual(endpoint.region, ['us-central1'], name);
    assert.equal(endpoint.serviceAccountEmail?.toCEL?.(), expected, name);
  }
  const deployed = Object.entries(triggers).filter(([, value]) => value?.__endpoint?.eventTrigger).map(([name]) => name);
  assert.deepEqual(deployed.sort(), [...names].sort());

  const terraform = await readFile(new URL('../../terraform/main.tf', import.meta.url), 'utf8');
  assert.match(terraform, /account_id\s+= "flashpaper-\$\{var\.environment\}-push"/);
  // Cleanup triggers delete legacy ciphertext from the default Firebase bucket.
  assert.match(terraform, /resource "google_storage_bucket_iam_member" "push_trigger_legacy_cleanup" \{[\s\S]*?firebasestorage\.app[\s\S]*?roles\/storage\.objectUser[\s\S]*?google_service_account\.push_trigger\.email/);
});
