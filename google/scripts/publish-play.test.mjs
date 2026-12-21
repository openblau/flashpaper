import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import test from 'node:test';
import { publish } from './publish-play.mjs';

const bundle = Buffer.from('signed bundle fixture');
const input = { mode: 'draft', token: 'test-token', bundle, build: '20' };
const uploaded = { versionCode: 20, sha256: createHash('sha256').update(bundle).digest('hex') };
const app = 'https://androidpublisher.googleapis.com/androidpublisher/v3/applications/com.joeblau.flashpaper/edits';
const beta = app + '/123/tracks/beta';
const upload = app.replace('/androidpublisher/v3/', '/upload/androidpublisher/v3/') + '/123/bundles?uploadType=media';

function mockPlay({ releases = [], metadata = uploaded, rejectCommit = false, rejectUpdate = false } = {}) {
  const calls = [];
  async function request(url, options) {
    const { method, body, headers } = options;
    calls.push(method + ' ' + url);
    assert.equal(headers.Authorization, 'Bearer test-token');
    assert.equal(options.redirect, 'error');
    if (method === 'POST' && url === app) return Response.json({ id: '123' });
    if (method === 'GET' && url === beta) return Response.json({ track: 'beta', releases });
    if (url === upload) {
      assert.equal(headers['Content-Type'], 'application/octet-stream');
      assert.deepEqual(body, bundle);
      return Response.json(metadata);
    }
    if (method === 'PUT' && url === beta) {
      return Response.json(rejectUpdate ? {} : JSON.parse(body));
    }
    if (url.endsWith(':validate')) return Response.json({ id: '123' });
    if (url.endsWith(':commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW')) {
      if (rejectCommit) return Response.json({ error: { message: 'Review pending' } }, { status: 409 });
      return Response.json({ id: '123' });
    }
    if (method === 'DELETE' && url === app + '/123') return new Response(null, { status: 204 });
    throw new Error('Unexpected Play request ' + method + ' ' + url);
  }
  return { calls, request };
}

for (const [mode, status] of [['draft', 'draft'], ['release', 'completed']]) {
  test(mode + ' targets only Open testing and validates before committing', async () => {
    const { calls, request } = mockPlay({ releases: [{ versionCodes: ['19'], status: 'completed' }] });
    await publish({ ...input, mode, request: (url, options) => {
      if (options.method === 'PUT') {
        assert.deepEqual(JSON.parse(options.body), {
          track: 'beta', releases: [{ name: 'build-20', versionCodes: ['20'], status }],
        });
      }
      return request(url, options);
    } });
    assert.deepEqual(calls, [
      'POST ' + app, 'GET ' + beta, 'POST ' + upload, 'PUT ' + beta,
      'POST ' + app + '/123:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW',
    ]);
  });
}

test('invalid actions, versions and credentials cannot start an edit', async () => {
  const { calls, request } = mockPlay();
  for (const bad of [{ mode: 'production' }, { mode: 'verify' }, { build: '0' }, { token: '' }, { build: '2100000001' }]) {
    await assert.rejects(publish({ ...input, ...bad, request }));
  }
  assert.deepEqual(calls, []);
});

for (const [name, options, message] of [
  ['version reuse', { releases: [{ status: 'completed', versionCodes: ['20'] }] }, /newer one/],
  ['version mismatch', { metadata: { ...uploaded, versionCode: 21 } }, /different build/],
  ['bundle mismatch', { metadata: { ...uploaded, sha256: 'bad' } }, /bundle hash/],
  ['unexpected track response', { rejectUpdate: true }, /did not confirm/],
  ['concurrent review', { rejectCommit: true }, /Review pending/],
]) {
  test(name + ' aborts the edit without retrying', async () => {
    const { calls, request } = mockPlay(options);
    await assert.rejects(publish({ ...input, request }), message);
    assert.equal(calls.at(-1), 'DELETE ' + app + '/123');
    assert.equal(calls.filter(call => call.includes(':commit')).length, options.rejectCommit ? 1 : 0);
    if (options.releases) assert.equal(calls.length, 3);
    if (options.metadata) assert.ok(!calls.some(call => call.startsWith('PUT ')));
  });
}

for (const [status, message] of [
  ['draft', /draft/],
  ['inProgress', /inProgress/],
  ['halted', /halted/],
  ['statusUnspecified', /unspecified/],
  ['futureState', /unsupported/],
]) {
  test(status + ' release state aborts before upload without being mistaken for completed', async () => {
    const { calls, request } = mockPlay({ releases: [{ status, versionCodes: ['19'] }] });
    await assert.rejects(publish({ ...input, request }), message);
    assert.deepEqual(calls, ['POST ' + app, 'GET ' + beta, 'DELETE ' + app + '/123']);
  });
}

test('completed release with omitted versionCodes proceeds cleanly and malformed versionCodes aborts', async () => {
  const { calls, request } = mockPlay({ releases: [{ status: 'completed' }] });
  await publish({ ...input, request });
  assert.deepEqual(calls, [
    'POST ' + app, 'GET ' + beta, 'POST ' + upload, 'PUT ' + beta,
    'POST ' + app + '/123:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW',
  ]);

  const bad = mockPlay({ releases: [{ status: 'completed', versionCodes: '19' }] });
  await assert.rejects(publish({ ...input, request: bad.request }), /malformed Open testing versionCodes/);
  assert.deepEqual(bad.calls, ['POST ' + app, 'GET ' + beta, 'DELETE ' + app + '/123']);
});
