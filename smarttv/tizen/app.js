/* Nova IPTV — Smart TV web app, stage 1 (shared core: Hisense/VIDAA, Samsung/Tizen, LG/webOS).
 * Plain JS, no build step, no external libraries (none could be vendored from this environment —
 * relies on each TV browser's native <video> HLS support; see the "Known limits" note at the bottom). */

var STORE_KEY = 'nova_iptv_tv_account';

var state = {
  screen: 'login',
  account: null,         // { server, user, pass }
  categories: [],         // [{category_id, category_name}]
  selectedCat: null,
  channels: [],           // channels in the selected category
  focusGroup: 'field',    // 'field' | 'cat' | 'channel'
  focusIndex: 0,
};

function $(id) { return document.getElementById(id); }

function showScreen(name) {
  document.querySelectorAll('.screen').forEach(function (el) { el.classList.remove('active'); });
  $(name + 'Screen').classList.add('active');
  state.screen = name;
}

/* ---------- Focus handling (D-pad / arrow-key navigation) ---------- */
// Every screen keeps its own flat list of focusable elements, rebuilt whenever that screen's
// content changes (category row, channel rows, login fields).
function setFocus(list, index) {
  list.forEach(function (el) { el.classList.remove('focused'); });
  if (!list.length) return;
  state.focusIndex = Math.max(0, Math.min(index, list.length - 1));
  var el = list[state.focusIndex];
  el.classList.add('focused');
  if (el.scrollIntoView) el.scrollIntoView({ block: 'nearest' });
}

function loginFocusables() {
  return [$('fServer'), $('fUser'), $('fPass'), $('loginBtn')];
}
function catFocusables() {
  return Array.prototype.slice.call(document.querySelectorAll('.cat-pill'));
}
function channelFocusables() {
  return Array.prototype.slice.call(document.querySelectorAll('.channel-row'));
}

/* ---------- Xtream Codes API ---------- */
function apiUrl(account, action, extra) {
  var base = account.server.replace(/\/+$/, '');
  var u = base + '/player_api.php?username=' + encodeURIComponent(account.user) +
    '&password=' + encodeURIComponent(account.pass);
  if (action) u += '&action=' + action;
  if (extra) u += extra;
  return u;
}

function streamUrl(account, streamId) {
  var base = account.server.replace(/\/+$/, '');
  return base + '/live/' + encodeURIComponent(account.user) + '/' + encodeURIComponent(account.pass) +
    '/' + streamId + '.m3u8';
}

function xtreamFetch(url) {
  // Xtream panels vary on CORS — most don't send Access-Control-Allow-Origin, which can block this
  // fetch entirely in a browser context (unlike the native Android/Windows apps, which aren't
  // subject to CORS). If every request fails, that's almost certainly why — see "Known limits" below.
  return fetch(url, { method: 'GET', mode: 'cors' }).then(function (r) {
    if (!r.ok) throw new Error('Server answered HTTP ' + r.status);
    return r.json();
  });
}

/* ---------- Login ----------
 * signIn() is shared by the manual "Sign in" button and by the automatic sign-in boot() tries
 * first with a saved account, so you don't have to retype your account every time you open this. */
function signIn(account, opts) {
  opts = opts || {};
  if (!opts.silent) $('loginError').textContent = 'Signing in…';
  return xtreamFetch(apiUrl(account, null, null)).then(function (info) {
    var ok = info && info.user_info && (info.user_info.auth === 1 || info.user_info.status === 'Active');
    if (!ok) {
      if (!opts.silent) $('loginError').textContent = 'Sign-in refused — check server/username/password.';
      return false;
    }
    state.account = account;
    try { localStorage.setItem(STORE_KEY, JSON.stringify(account)); } catch (e) { /* storage may be unavailable on some TV browsers */ }
    loadCategories();
    return true;
  }).catch(function (err) {
    if (!opts.silent) {
      $('loginError').textContent = 'Could not reach the server (' + err.message + '). ' +
        'If this keeps happening, the server may be blocking browser requests (CORS) — see the project notes.';
    }
    return false;
  });
}

function tryLogin() {
  var server = $('fServer').value.trim();
  var user = $('fUser').value.trim();
  var pass = $('fPass').value.trim();
  $('loginError').textContent = '';
  if (!server || !user || !pass) {
    $('loginError').textContent = 'Enter server, username and password.';
    return;
  }
  signIn({ server: server, user: user, pass: pass });
}

/* ---------- Channel list ---------- */
function loadCategories() {
  showScreen('channels');
  $('statusLine').textContent = 'Loading categories…';
  xtreamFetch(apiUrl(state.account, 'get_live_categories', null)).then(function (cats) {
    state.categories = cats || [];
    renderCategories();
    if (state.categories.length) selectCategory(state.categories[0].category_id);
    else { $('statusLine').textContent = 'No live categories on this account.'; }
  }).catch(function (err) {
    $('statusLine').textContent = 'Could not load categories (' + err.message + ').';
  });
}

function renderCategories() {
  var row = $('catRow');
  row.innerHTML = '';
  state.categories.forEach(function (c) {
    var pill = document.createElement('div');
    pill.className = 'cat-pill' + (c.category_id === state.selectedCat ? ' selected' : '');
    pill.textContent = c.category_name;
    pill.dataset.catId = c.category_id;
    pill.addEventListener('click', function () {
      state.focusGroup = 'cat';
      setFocus(catFocusables(), state.categories.indexOf(c));
      selectCategory(c.category_id);
    });
    row.appendChild(pill);
  });
}

function selectCategory(catId) {
  state.selectedCat = catId;
  renderCategories();
  $('statusLine').textContent = 'Loading channels…';
  xtreamFetch(apiUrl(state.account, 'get_live_streams', '&category_id=' + encodeURIComponent(catId)))
    .then(function (streams) {
      state.channels = streams || [];
      renderChannels();
      $('statusLine').textContent = state.channels.length + ' channel(s)';
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), 0);
    }).catch(function (err) {
      $('statusLine').textContent = 'Could not load channels (' + err.message + ').';
    });
}

function renderChannels() {
  var list = $('channelList');
  list.innerHTML = '';
  state.channels.forEach(function (ch, i) {
    var row = document.createElement('div');
    row.className = 'channel-row';
    row.dataset.streamId = ch.stream_id;
    row.innerHTML = '<span class="channel-num">' + (i + 1) + '</span><span>' + (ch.name || 'Channel') + '</span>';
    row.addEventListener('click', function () {
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), i);
      playChannel(ch);
    });
    list.appendChild(row);
  });
}

/* ---------- Playback ----------
 * Most smart TV browsers (Tizen, webOS) and Safari/WebKit play an .m3u8 URL natively in a plain
 * <video> tag. Chromium-based browsers (Chrome, and most Android browsers including the one you
 * likely tested with) do NOT support HLS natively at all — they need hls.js, which demuxes the
 * HLS segments in JavaScript and feeds them in through the Media Source Extensions API. hls.js is
 * loaded from a CDN in index.html; this just picks whichever path the current browser supports. */
var hlsInstance = null;

function showPlayerError(msg) {
  var hint = $('playerHint');
  hint.textContent = msg;
  hint.style.color = '#ff6b6b';
}

function playChannel(ch) {
  showScreen('player');
  $('playerTitle').textContent = ch.name || 'Channel';
  var hint = $('playerHint');
  hint.style.color = '';
  hint.textContent = 'Loading…';
  var video = $('video');
  var url = streamUrl(state.account, ch.stream_id);

  // A plain <video> gives no useful reason when a stream fails — this is the only signal we get
  // for the native-HLS path (Tizen/webOS/Safari). Without it, a broken stream is just a black
  // screen forever with no clue why.
  video.onerror = function () {
    var code = video.error ? video.error.code : 0;
    var reason = { 1: 'playback aborted', 2: 'network error', 3: 'the stream could not be decoded', 4: 'the source isn’t supported' }[code] || 'unknown error';
    showPlayerError('Could not play this channel (' + reason + '). The server may not support this format, or is blocking this connection.');
  };

  // hls.js is checked FIRST, not as a fallback: several Android/Chromium-based browsers report
  // canPlayType('application/vnd.apple.mpegurl') as supported when they can't actually decode it
  // (confirmed — this is exactly what produced the silent black screen / "source isn't supported"
  // error). hls.js uses Media Source Extensions directly, which is far more reliably supported
  // than trusting a browser's own HLS claim. Native <video> is now only used when hls.js itself
  // isn't available at all (older/non-MSE TV browsers, or genuine Safari/WebKit HLS playback).
  if (window.Hls && Hls.isSupported()) {
    hlsInstance = new Hls();
    hlsInstance.on(Hls.Events.ERROR, function (event, data) {
      if (!data.fatal) return; // hls.js retries plenty of non-fatal errors on its own
      var reason =
        data.type === 'networkError' ? 'could not reach the stream (' + (data.details || 'network error') + ')' :
        data.type === 'mediaError' ? 'the stream could not be decoded (' + (data.details || 'media error') + ')' :
        (data.details || 'unknown error');
      showPlayerError('Could not play this channel: ' + reason + '.');
    });
    hlsInstance.on(Hls.Events.MANIFEST_PARSED, function () {
      hint.style.color = '';
      hint.textContent = 'Back to return to the channel list';
    });
    hlsInstance.loadSource(url);
    hlsInstance.attachMedia(video);
  } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
    // hls.js itself isn't available (failed to load, or an older TV browser without MSE) — fall
    // back to whatever native HLS support the browser claims to have.
    video.src = url;
  } else {
    showPlayerError('This browser cannot play HLS video at all — try a different browser.');
    return;
  }
  video.play().catch(function () { /* autoplay can be blocked until a user gesture; the tap/Enter that got us here counts as one on most browsers */ });
}

function stopPlayback() {
  var video = $('video');
  if (hlsInstance) { try { hlsInstance.destroy(); } catch (e) {} hlsInstance = null; }
  try { video.pause(); video.removeAttribute('src'); video.load(); } catch (e) {}
}

/* ---------- Key handling (normalised across Tizen / webOS / VIDAA / generic) ---------- */
var BACK_KEYCODES = [8, 27, 461, 10009];   // Backspace, Esc, webOS Back, Tizen Back
function isBackKey(e) {
  if (BACK_KEYCODES.indexOf(e.keyCode) !== -1) return true;
  var k = e.key || '';
  return k === 'Back' || k === 'GoBack' || k === 'Escape' || k === 'BrowserBack';
}

function onKeyDown(e) {
  if (isBackKey(e)) { onBack(); e.preventDefault(); return; }

  switch (state.screen) {
    case 'login': return onLoginKey(e);
    case 'channels': return onChannelsKey(e);
    case 'player': return; // only Back matters on the player screen, handled above
  }
}

function onLoginKey(e) {
  var list = loginFocusables();
  if (e.keyCode === 40) { setFocus(list, state.focusIndex + 1); e.preventDefault(); }
  else if (e.keyCode === 38) { setFocus(list, state.focusIndex - 1); e.preventDefault(); }
  else if (e.keyCode === 13) {
    var el = list[state.focusIndex];
    if (el === $('loginBtn')) tryLogin();
    else if (el && el.tagName !== 'INPUT') {} // no-op
  }
}

function onChannelsKey(e) {
  if (state.focusGroup === 'cat') {
    var cats = catFocusables();
    if (e.keyCode === 39) { setFocus(cats, state.focusIndex + 1); e.preventDefault(); }
    else if (e.keyCode === 37) { setFocus(cats, state.focusIndex - 1); e.preventDefault(); }
    else if (e.keyCode === 40) { state.focusGroup = 'channel'; setFocus(channelFocusables(), 0); e.preventDefault(); }
    else if (e.keyCode === 13) { selectCategory(cats[state.focusIndex].dataset.catId); }
    return;
  }
  // focusGroup === 'channel'
  var rows = channelFocusables();
  if (e.keyCode === 40) { setFocus(rows, state.focusIndex + 1); e.preventDefault(); }
  else if (e.keyCode === 38) {
    if (state.focusIndex === 0) { state.focusGroup = 'cat'; setFocus(catFocusables(), 0); }
    else setFocus(rows, state.focusIndex - 1);
    e.preventDefault();
  } else if (e.keyCode === 13) {
    var ch = state.channels[state.focusIndex];
    if (ch) playChannel(ch);
  }
}

function onBack() {
  if (state.screen === 'player') { stopPlayback(); showScreen('channels'); return; }
  if (state.screen === 'channels') {
    // Exit the app on platforms that expose it; otherwise nothing (can't force-close a browser tab).
    try { if (window.tizen && tizen.application) tizen.application.getCurrentApplication().exit(); } catch (e) {}
    try { if (window.webOS && webOS.platformBack) webOS.platformBack(); } catch (e) {}
    return;
  }
  // On the login screen, Back has nothing sensible to do — leave it to the platform's own default.
}

/* ---------- Boot ---------- */
function boot() {
  document.addEventListener('keydown', onKeyDown);

  // Leaving the page by accident (a stray back-gesture, an accidental tap outside the app) now
  // asks for confirmation first — most browsers show their own generic "Leave site?" Yes/No
  // wording rather than this message, but the confirmation itself is what matters.
  window.addEventListener('beforeunload', function (e) {
    e.preventDefault();
    e.returnValue = 'Leave Nova IPTV?';
    return e.returnValue;
  });

  var saved = null;
  try { saved = JSON.parse(localStorage.getItem(STORE_KEY) || 'null'); } catch (e) {}
  if (saved && saved.server) {
    $('fServer').value = saved.server; $('fUser').value = saved.user; $('fPass').value = saved.pass;
  }
  setFocus(loginFocusables(), 0);
  $('loginBtn').addEventListener('click', tryLogin);
  // Touch devices (a phone used to test this, or a TV browser with a touchscreen remote) have no
  // hardware Back key, so give them an on-screen way to leave the player too.
  $('playerBackBtn').addEventListener('click', function () { stopPlayback(); showScreen('channels'); });
  [$('fServer'), $('fUser'), $('fPass')].forEach(function (el, i) {
    el.addEventListener('click', function () { setFocus(loginFocusables(), i); });
  });

  // Auto sign-in with the saved account, so you land straight on the channel list instead of
  // retyping your account every time — the sign-in screen (with a "Sign out" way back to it,
  // coming with the top navigation bar) is still there if it fails or there's no saved account.
  if (saved && saved.server) {
    $('loginError').textContent = 'Signing in…';
    signIn(saved, { silent: true }).then(function (ok) {
      if (!ok) $('loginError').textContent = '';
    });
  }
}

document.addEventListener('DOMContentLoaded', boot);

/* ---------- Known limits (stage 1) ----------
 * - No hls.js: relies on each TV browser's native <video> HLS support. Expected fine on real Tizen/
 *   webOS/VIDAA hardware (all WebKit-based with native HLS), but genuinely unverified from here —
 *   there's no real TV browser available in this environment to test against.
 * - CORS: player_api.php calls go straight from the TV browser to your Xtream server. If that server
 *   doesn't send CORS headers, the channel list will fail to load even though the server itself is fine.
 *   <video> playback itself is not subject to the same restriction.
 * - No downloads, casting, Web tab, EPG, or VOD yet — live channels only, by design, for stage 1.
 */
