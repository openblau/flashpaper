// Only the group and admin labels are public. The invitation stays in the fragment.
const generic = document.getElementById('generic');
const previewURL = generic.src;
const previewAlt = generic.alt;
const card = document.getElementById('card');
const actions = document.getElementById('actions');
const message = document.getElementById('message');
const openLink = document.getElementById('open');
let expirationTimer;

async function showCard(token, name, admin) {
  const [{ draw }] = await Promise.all([
    // Keep the page's asset fingerprint so caches never pair this page with older artwork.
    import('./art/card.js' + new URL(import.meta.url).search),
    ...['Pen', 'Barlow', 'Body', 'Bold', 'Newsreader'].map(face => document.fonts.load('32px ' + face)),
    ...Array.from(document.querySelectorAll('img[data-src]'), img => {
      if (!img.src) img.src = img.dataset.src;
      return img.decode();
    }),
  ]);
  if (location.hash !== '#' + token || !openLink.href) return;
  draw(card, name, admin);
  generic.hidden = true;
  card.hidden = false;
}

function showInvitation() {
  window.clearTimeout(expirationTimer);
  expirationTimer = undefined;
  const token = location.hash.slice(1);
  actions.hidden = true;
  generic.hidden = false;
  if (generic.src !== previewURL) generic.src = previewURL;
  generic.alt = previewAlt;
  card.hidden = true;
  card.removeAttribute('aria-label');
  openLink.removeAttribute('href');
  message.textContent = 'Open the complete invitation link you received from the group owner.';
  if (!/^[A-Za-z0-9_-]{115,259}$/.test(token)) return;
  try {
    const raw = atob(token.replaceAll('-', '+').replaceAll('_', '/'));
    if (raw.slice(32, 37) !== 'FPG1\x01') return;
    // PhoneGroupLink is the owner's 32 bytes followed by the FPG1 header and UTF-8 title.
    const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
    const deadline = new DataView(bytes.buffer).getBigInt64(77) + 86400000n;
    const remaining = deadline - BigInt(Date.now());
    if (remaining <= 0n) {
      message.textContent = 'This link has expired. Ask the group owner for a new one.';
      return;
    }
    const name = new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(85)).trim();
    if (!name) return;
    message.textContent = 'Review the group in Flashpaper before you join. This link works once and expires after 24 hours.';
    openLink.href = 'com.joeblau.flashpaper.join://group/#' + token;
    actions.hidden = false;
    expirationTimer = window.setTimeout(showInvitation, Number(remaining > 2147483647n ? 2147483647n : remaining));
    // Artwork is optional. Even on a slow connection the link should work immediately.
    // The token decides the title. Ignore any byline from a mismatched preview.
    const matches = generic.dataset.group === name;
    if (!matches && (generic.dataset.group || generic.dataset.admin)) {
      generic.src = '/join/card.jpg';
      generic.alt = 'Join a group on Flashpaper';
    }
    showCard(token, name, matches ? generic.dataset.admin : '').catch(() => {});
  } catch {
    message.textContent = 'This invitation is incomplete. Ask the group owner for a new link.';
  }
}
showInvitation();
window.addEventListener('hashchange', showInvitation);
window.addEventListener('pageshow', event => { if (event.persisted) showInvitation(); });
document.addEventListener('visibilitychange', () => { if (!document.hidden) showInvitation(); });
