/* BleedSeed: glue between the photo editor and the vault (replaces Seedling's native.js).
   Loaded after the editor's main script, so its functions and settings already exist.
   The page is served by the app itself; it has no network access. */
(function () {
  const A = window.BleedSeed;               // Android bridge (EditorActivity.Bridge)
  if (!A) return;
  const Q = new URLSearchParams(location.search);
  const MODE = Q.get('mode') || 'home';     // home | edit | sticker
  const SRC = Q.get('src');                 // /vault/photos/<name>

  /* ---------- one light model only ---------- */
  delete MODELS.detailed;
  delete MODELS.detailedFull;
  if (SET.model !== 'fast') { SET.model = 'fast'; saveSet(); }
  /* theme always follows the phone, like the rest of BleedSeed */
  if (SET.theme !== 'system') { SET.theme = 'system'; saveSet(); applySettings(); }

  /* ---------- settings: the vault's own settings first, and drop what doesn't apply inside the vault ---------- */
  const EMBED = !!(A.embedded && A.embedded());
  const esc = t => String(t).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
  function vaultSection() {
    let rows = [];
    try { rows = JSON.parse(A.vaultRows()); } catch (e) {}
    if (!rows.length) return null;
    const sec = document.createElement('section');
    sec.dataset.vaultSection = '';
    sec.innerHTML = '<h3>BleedSeed</h3>' + rows.map(r =>
      `<button class="srow link" data-vault="${esc(r.id)}"><span>${esc(r.title)}<small>${esc(r.value)}</small></span><i>›</i></button>`).join('') +
      '<button class="srow link" data-vault-lock><span>Lock now<small>Closes BleedSeed until you unlock it again</small></span><i>›</i></button>';
    sec.querySelectorAll('[data-vault]').forEach(b => b.onclick = () => A.vaultTap(b.dataset.vault));
    sec.querySelector('[data-vault-lock]').onclick = () => A.lock();
    return sec;
  }
  window.bleedseedSettingsChanged = function () { if (shown('#settings')) renderSettings(); };
  const origRender = renderSettings;
  renderSettings = async function () {
    await origRender.apply(this, arguments);
    const B = document.getElementById('setBody'); if (!B) return;
    // openSettings renders twice at once; drop any earlier copy so the section shows only once
    B.querySelectorAll('[data-vault-section]').forEach(e => e.remove());
    if (EMBED) { const v = vaultSection(); if (v) B.prepend(v); }
    B.querySelectorAll('section').forEach(sec => {
      const h = sec.querySelector('h3'); const t = h ? h.textContent : '';
      if (t === 'AI subject model') sec.remove();
      if (t === 'About') {   // keep only the open-source licences
        sec.querySelectorAll('.about, [data-legal="privacy"], [data-legal="terms"], .shelp, .srow:not(.link)').forEach(e => e.remove());
      }
    });
    B.querySelectorAll('#sTheme').forEach(e => { const row = e.closest('.srow'); if (row) row.remove(); });
  };

  /* ---------- saving goes into the vault, never the phone's gallery ---------- */
  const blobToBase64 = blob => new Promise((res, rej) => { const r = new FileReader(); r.onload = () => res(String(r.result).split(',')[1]); r.onerror = () => rej(r.error); r.readAsDataURL(blob); });
  async function toVault(canvas, type, kind) {
    const blob = await new Promise(r => canvas.toBlob(r, type, .92));
    if (!blob) { toast('That image is too large to save. Try a smaller size in Settings.'); return false; }
    const ok = A.saveImage(await blobToBase64(blob), type, kind);
    if (ok) buzz(14); else toast('The image could not be saved. Please try again.');
    return ok;
  }
  window.saveCanvas = async function (c, filename, type = 'image/png') { await toVault(c, type, 'photo'); };

  /* A finished sticker lives only in the editor's own shelf (its IndexedDB), usable while editing.
     It is never written into the photo vault. */
  let stickerMade = false, stickerPending = false;
  const origGalAdd = galAdd;
  galAdd = async function (kind, canvas, meta = {}) {
    if (kind === 'sticker') stickerPending = true;
    const before = GAL.items[0];
    const r = await origGalAdd.apply(this, arguments);
    if (kind === 'sticker') {
      stickerMade = true;
      stickerPending = false;
      // the editor only adds the item to its list once storage accepted it
      const saved = GAL.items[0] && GAL.items[0] !== before && GAL.items[0].kind === 'sticker';
      if (saved) buzz(14);
      if (MODE === 'sticker') {
        if (saved) { toast('Sticker saved to Brain'); setTimeout(() => A.close(), 450); }
        else toast('The sticker could not be saved. Please tell the developer.');   // stay open: it's still on the canvas
      }
    }
    return r;
  };

  /* Coming back to this screen: reload the sticker shelf from storage, so stickers made on another
     editor screen (Photo → Make sticker) show up straight away. */
  window.bleedseedResume = function () { if (MODE === 'home' && typeof galLoad === 'function') galLoad(); };
  document.addEventListener('visibilitychange', () => { if (!document.hidden) window.bleedseedResume(); });

  /* ---------- picking a vault photo from inside the editor ----------
     The app answers the file chooser by calling bleedseedPick() with an in-app URL (decrypted by the app),
     and we hand that to whichever file input was tapped, so the editor's own handlers run unchanged. */
  let lastInput = null;
  document.addEventListener('click', e => {
    const l = e.target.closest && e.target.closest('label[for]');
    const t = l ? document.getElementById(l.htmlFor) : (e.target.matches && e.target.matches('input[type=file]') ? e.target : null);
    if (t && t.type === 'file') lastInput = t;
  }, true);
  window.bleedseedPick = async function (url, name) {
    const input = lastInput || document.getElementById('filePhoto');
    try {
      const blob = await (await fetch(url)).blob();
      const file = new File([blob], name || 'photo', { type: blob.type || 'image/jpeg' });
      const dt = new DataTransfer(); dt.items.add(file);
      input.files = dt.files;
      input.dispatchEvent(new Event('change', { bubbles: true }));
    } catch (e) { toast('That photo could not be opened'); }
  };

  /* ---------- haptics ---------- */
  window.buzz = function (pattern) { if (!SET.haptics) return; try { A.vibrate(JSON.stringify(Array.isArray(pattern) ? pattern : [pattern])); } catch (e) {} };

  /* ---------- bar colours follow whatever screen is showing ---------- */
  const css = n => getComputedStyle(document.documentElement).getPropertyValue(n).trim();
  const shown = sel => { const e = document.querySelector(sel); return e && !e.hidden; };
  // Runs at most once per frame, and only calls into the app when the colour or home state actually changed
  // (it used to run for every change to the page while editing).
  function syncBarsNow() {
    barFrame = 0;
    const top = (shown('#home') || shown('#settings') || document.getElementById('legalPage')) ? css('--hbg') : css('--mat');
    if (top !== lastTop) { lastTop = top; try { A.bars(top, top); } catch (e) {} }
    // the home screen's tab bar shows (and tabs can swipe) only while the editor's own home is up
    const atHome = shown('#home') && !shown('#settings') && !shown('#overlay') && !document.getElementById('legalPage');
    if (atHome !== lastHome) { lastHome = atHome; try { A.homeState(atHome); } catch (e) {} }
  }
  function syncBars() { if (!barFrame) barFrame = requestAnimationFrame(syncBarsNow); }
  let lastHome = null, lastTop = null, barFrame = 0;
  new MutationObserver(syncBars).observe(document.body, { subtree: true, attributes: true, attributeFilter: ['hidden'], childList: true });
  new MutationObserver(syncBars).observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
  matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => { lastTop = null; syncBars(); });
  syncBarsNow();

  /* ---------- home: "Continue editing" only when there's real work ---------- */
  const origShowHome = showHome;
  showHome = function () {
    origShowHome.apply(this, arguments);
    const c = document.getElementById('homeContinue');
    if (c) c.hidden = !layers.some(l => !l.sample);
  };

  /* ---------- leaving the editor ---------- */
  const back = document.getElementById('vaultBack');
  if (back && EMBED) {
    // on the home screen the editor is the main menu: this button locks the vault instead
    back.setAttribute('aria-label', 'Lock');
    back.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M6.5 11h11q1.5 0 1.5 1.5v6q0 1.5-1.5 1.5h-11Q5 20 5 18.5v-6Q5 11 6.5 11zM8 11V8a4 4 0 0 1 8 0v3"/></svg>';
    back.onclick = () => A.lock();
  } else if (back) back.onclick = () => A.close();

  /* Android back: step back one level; from the editor's home (or a photo opened from the vault), leave */
  window.bleedseedBack = function () {
    const legal = document.getElementById('legalPage');
    if (legal) { legal.remove(); return 'stay'; }
    if (shown('#overlay')) {
      const pk = document.getElementById('pkCancel');
      if (pk) pk.click(); else if (!busy) closeOverlay();
      return 'stay';
    }
    if (shown('#settings')) { closeSettings(); return 'stay'; }
    if (shown('#ts')) { const x = document.getElementById('tsCancel'); if (x) x.click(); return 'stay'; }
    if (railPopKey) { closeRailPop(); return 'stay'; }
    if (railOpen) { toggleRail(false); return 'stay'; }
    if (typeof mode !== 'undefined' && mode !== 'main') { mode = 'main'; refresh(); return 'stay'; }
    if (MODE !== 'home') return 'exit';            // opened on a photo: back returns to it
    if (!shown('#home')) { showHome(); return 'stay'; }
    return 'exit';
  };

  /* ---------- opened from a photo: Edit, or Make sticker ---------- */
  async function openFromVault() {
    if (!SRC || !SRC.startsWith('/vault/photos/')) return;   // only ever a vault photo served by the app
    let blob;
    try { blob = await (await fetch(SRC)).blob(); } catch (e) { toast('That photo could not be opened'); A.close(); return; }
    const small = navigator.deviceMemory && navigator.deviceMemory <= 4;
    try {
      const c = await fileToCanvas(blob, small ? 1280 : 1600);
      openAsCanvas(c, 'Photo');
      if (MODE === 'sticker') {
        startCutout(scaled(c, small ? 768 : 1024), null);
        // cancelling the picker (without making a sticker) goes straight back to the photo
        const watch = setInterval(() => {
          if (picker || busy || stickerPending) return;
          clearInterval(watch);
          if (!stickerMade) A.close();
        }, 250);
        window.addEventListener('pagehide', () => clearInterval(watch), { once: true });
      }
    } catch (err) { console.error(err); toast('That file could not be opened as an image'); A.close(); }
  }
  /* the editor builds its sample canvas on start; open the vault photo once that's done */
  (function waitReady(n) {
    if (typeof layers !== 'undefined' && layers.length) { if (MODE !== 'home') openFromVault(); return; }
    if (n > 200) return; setTimeout(() => waitReady(n + 1), 25);
  })(0);
  if (MODE !== 'home') { const h = document.getElementById('home'); if (h) h.hidden = true; }
})();
