// The fragment stays on this device. Link previews only see the generic artwork.
const generic = document.getElementById('generic');
const card = document.getElementById('card');
const actions = document.getElementById('actions');
const message = document.getElementById('message');
const openLink = document.getElementById('open');

async function showCard(token, name) {
  const [{ draw }] = await Promise.all([
    import('./art/card.js'),
    ...['Pen', 'Barlow', 'Bold'].map(face => document.fonts.load('32px ' + face)),
    ...Array.from(document.querySelectorAll('img[data-src]'), img => {
      if (!img.src) img.src = img.dataset.src;
      return img.decode();
    }),
  ]);
  if (location.hash !== '#' + token) return;
  draw(card, name, '');
  generic.hidden = true;
  card.hidden = false;
}

function showInvitation() {
  const token = location.hash.slice(1);
  actions.hidden = true;
  generic.hidden = false;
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
    const generation = new DataView(bytes.buffer).getBigInt64(77);
    if (generation <= BigInt(Date.now() - 86400000)) {
      message.textContent = 'This link has expired. Ask the group owner for a new one.';
      return;
    }
    const name = new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(85)).trim();
    if (!name) return;
    message.textContent = 'Review the group in Flashpaper before you join. This link works once and expires after 24 hours.';
    openLink.href = 'com.joeblau.flashpaper.join://group/#' + token;
    actions.hidden = false;
    // Artwork is optional. Even on a slow connection the link should work immediately.
    showCard(token, name).catch(() => {});
  } catch {
    message.textContent = 'This invitation is incomplete. Ask the group owner for a new link.';
  }
}
showInvitation();
window.addEventListener('hashchange', showInvitation);
