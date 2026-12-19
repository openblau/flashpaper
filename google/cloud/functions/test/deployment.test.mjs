import assert from 'node:assert/strict';
import { test } from 'node:test';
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
