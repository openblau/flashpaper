import assert from 'node:assert/strict';
import test from 'node:test';

function tokenAt(generation) {
  const bytes = new Uint8Array(89);
  bytes.set([70, 80, 71, 49, 1], 32);
  new DataView(bytes.buffer).setBigInt64(77, BigInt(generation));
  bytes.set(new TextEncoder().encode('Crew'), 85);
  return Buffer.from(bytes).toString('base64url');
}

test('open invitations expire on schedule and are checked after browser resume', async t => {
  const windowListeners = {};
  const documentListeners = {};
  const elements = {
    generic: { src: 'https://flashpaper-app.web.app/join/card.jpg', alt: 'Preview', dataset: { group: 'Crew', admin: '' } },
    card: { hidden: true, removeAttribute(name) { delete this[name]; } },
    actions: { hidden: true },
    message: { textContent: '' },
    open: { removeAttribute(name) { delete this[name]; } },
  };
  let timer;
  let now = 1_800_000_000_000;
  const previous = { document: globalThis.document, location: globalThis.location, window: globalThis.window };
  globalThis.location = { hash: '#' + tokenAt(now - 86_400_000 + 1_000) };
  globalThis.window = {
    addEventListener(name, listener) { windowListeners[name] = listener; },
    clearTimeout() { timer = undefined; },
    setTimeout(callback, delay) { timer = { callback, delay }; return 1; },
  };
  globalThis.document = {
    hidden: false,
    fonts: { load: () => Promise.reject(new Error('Artwork is outside this test')) },
    getElementById: id => elements[id],
    querySelectorAll: () => [],
    addEventListener(name, listener) { documentListeners[name] = listener; },
  };
  t.mock.method(Date, 'now', () => now);
  t.after(() => {
    for (const [key, value] of Object.entries(previous)) {
      if (value === undefined) delete globalThis[key];
      else globalThis[key] = value;
    }
  });

  await import('../../hosting/public/join/open.js');
  assert.equal(elements.actions.hidden, false);
  assert.ok(elements.open.href.includes(location.hash.slice(1)));
  assert.deepEqual(timer.delay, 1_000);

  now += 1_000;
  timer.callback();
  assert.equal(elements.actions.hidden, true);
  assert.equal(elements.open.href, undefined);
  assert.match(elements.message.textContent, /expired/);

  location.hash = '#' + tokenAt(now - 86_400_000 + 500);
  windowListeners.hashchange();
  assert.equal(elements.actions.hidden, false);
  document.hidden = true;
  now += 500;
  document.hidden = false;
  documentListeners.visibilitychange();
  assert.equal(elements.actions.hidden, true);
  assert.equal(elements.open.href, undefined);
  assert.match(elements.message.textContent, /expired/);

  location.hash = '#' + tokenAt(now - 86_400_000 + 500);
  windowListeners.hashchange();
  assert.equal(elements.actions.hidden, false);
  now += 500;
  windowListeners.pageshow({ persisted: true });
  assert.equal(elements.actions.hidden, true);
  assert.equal(elements.open.href, undefined);
  assert.match(elements.message.textContent, /expired/);
});
