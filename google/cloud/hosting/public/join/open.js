// Never send the fragment to the server or redeem it in a link preview.
function showInvitation() {
  const token = location.hash.slice(1);
  const actions = document.getElementById('actions');
  const message = document.getElementById('message');
  const open = document.getElementById('open');
  actions.hidden = true;
  open.removeAttribute('href');
  message.textContent = 'Open the complete invitation link you received from the group owner.';
  if (!/^[A-Za-z0-9_-]{115,259}$/.test(token)) return;
  try {
    const raw = atob(token.replaceAll('-', '+').replaceAll('_', '/'));
    if (raw.slice(32, 37) !== 'FPG1\x01') return;
    const generation = new DataView(Uint8Array.from(raw, c => c.charCodeAt(0)).buffer).getBigInt64(77);
    if (generation <= BigInt(Date.now() - 86400000)) {
      message.textContent = 'This link has expired. Ask the group owner for a new one.';
      return;
    }
    message.textContent = 'Review the group in Flashpaper before you join. This link works once and expires after 24 hours.';
    open.href = 'com.joeblau.flashpaper.join://group/#' + token;
    actions.hidden = false;
  } catch {
    message.textContent = 'This invitation is incomplete. Ask the group owner for a new link.';
  }
}
showInvitation();
window.addEventListener('hashchange', showInvitation);
