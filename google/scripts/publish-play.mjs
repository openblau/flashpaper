import { createHash } from 'node:crypto';
import { appendFile, readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';

// Open testing on the default form factor is always "beta" in the Publisher API.
const application = '/androidpublisher/v3/applications/com.joeblau.flashpaper';
const host = 'https://androidpublisher.googleapis.com';
const track = 'beta';

export async function publish({ mode, build, bundle, token, request = fetch }) {
  if (mode !== 'draft' && mode !== 'release') throw new Error('Expected draft or release');
  if (!/^[1-9][0-9]{0,9}$/.test(build) || Number(build) > 2100000000) {
    throw new Error('Invalid Android version code');
  }
  if (!token || !bundle?.length) throw new Error('Missing Play token or signed bundle');
  const status = mode === 'release' ? 'completed' : 'draft';

  async function api(method, path, data) {
    const upload = Buffer.isBuffer(data);
    const url = host + (upload ? '/upload' : '') + application + '/edits' + path;
    const response = await request(url, {
      method,
      headers: {
        Authorization: 'Bearer ' + token,
        'Content-Type': upload ? 'application/octet-stream' : 'application/json',
      },
      body: upload ? data : JSON.stringify(data),
      redirect: 'error',
      signal: AbortSignal.timeout(upload ? 180_000 : 60_000),
    });
    if (!response.ok) {
      const details = await response.json().catch(() => ({}));
      throw new Error(`Play ${method} ${path} failed (${response.status}): ${details.error?.message || response.statusText}`);
    }
    if (method !== 'DELETE') return response.json();
  }

  const edit = await api('POST', '', {});
  if (!edit.id) throw new Error('Play did not return an edit ID');
  const path = '/' + encodeURIComponent(edit.id);
  const beta = path + '/tracks/' + track;
  try {
    const current = await api('GET', beta);
    if (current.track !== track) throw new Error('Unexpected Play track');
    for (const release of current.releases ?? []) {
      if (release.status === 'completed') {
        const codes = release.versionCodes ?? [];
        if (!Array.isArray(codes)) {
          throw new Error('Play returned malformed Open testing versionCodes');
        }
        if (codes.some(code => Number(code) >= Number(build))) {
          throw new Error('Open testing already has this build or a newer one');
        }
        continue;
      }
      if (['draft', 'inProgress', 'halted'].includes(release.status)) {
        throw new Error(`Resolve the existing Open testing ${release.status} release in Play Console first`);
      }
      if (release.status === 'statusUnspecified') {
        throw new Error('Play returned an unspecified Open testing release status; inspect Play Console before retrying');
      }
      throw new Error(`Play returned an unsupported Open testing release status: ${release.status}`);
    }

    const uploaded = await api('POST', path + '/bundles?uploadType=media', bundle);
    const hash = createHash('sha256').update(bundle).digest('hex');
    if (String(uploaded.versionCode) !== build || uploaded.sha256 !== hash) {
      throw new Error('Play returned a different build number or bundle hash');
    }

    const result = await api('PUT', beta, {
      track,
      releases: [{ name: 'build-' + build, versionCodes: [build], status }],
    });
    if (result.track !== track || !result.releases?.some(
      release => release.status === status && release.versionCodes?.includes(build)
    )) {
      throw new Error('Play did not confirm the requested Open testing release');
    }
    // Commit validates atomically and Google's default can interrupt an unrelated review in progress.
    await api('POST', path + ':commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW');
  } catch (error) {
    // A timed-out commit may already have succeeded. Never automatically resubmit it.
    await api('DELETE', path).catch(() => {
      console.warn('Could not discard the edit. Check Play Console before retrying.');
    });
    throw error;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [, , mode, build, file] = process.argv;
  const bundle = await readFile(file);
  await publish({ mode, build, bundle, token: process.env.PLAY_ACCESS_TOKEN });
  const action = mode === 'draft' ? 'Saved draft for' : 'Submitted';
  const summary = `${action} build-${build} on Google Play Open testing. Check Play Console for availability.`;
  console.log(summary);
  if (process.env.GITHUB_STEP_SUMMARY) {
    await appendFile(process.env.GITHUB_STEP_SUMMARY, summary + '\n');
  }
}
