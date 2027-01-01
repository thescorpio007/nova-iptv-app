/* Nova IPTV — Smart TV web app, stage 1 (shared core: Hisense/VIDAA, Samsung/Tizen, LG/webOS).
 * Plain JS, no build step. The one external library is Video.js (loaded from a CDN in index.html),
 * which provides the player itself — control bar and HLS decoding both — see the "Playback" section. */

var STORE_KEY = 'nova_iptv_tv_account';

var state = {
  screen: 'login',
  account: null,         // { server, user, pass }
  categories: [],         // [{category_id, category_name}]
  selectedCat: null,
  channels: [],           // channels in the selected category
  activeTab: 'live',      // 'live' | 'films' | 'series' | 'settings'
  focusGroup: 'field',    // 'field' | 'nav' | 'cat' | 'channel'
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
function navFocusables() {
  return Array.prototype.slice.call(document.querySelectorAll('.nav-tab'));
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

/* ---------- Top navigation (Live TV / Films / Series / Settings) ---------- */
function selectTab(name) {
  state.activeTab = name;
  document.querySelectorAll('.nav-tab').forEach(function (t) {
    t.classList.toggle('active', t.dataset.tab === name);
  });
  document.querySelectorAll('.tab-view').forEach(function (v) {
    v.classList.toggle('active', v.id === 'tab' + name.charAt(0).toUpperCase() + name.slice(1));
  });
  if (name === 'live') {
    state.focusGroup = 'cat';
    setFocus(catFocusables(), 0);
  } else {
    state.focusGroup = 'nav';
    setFocus(navFocusables(), navFocusables().map(function (t) { return t.dataset.tab; }).indexOf(name));
  }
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
 * Video.js is the player: it gives a full control bar (seek, volume, fullscreen, quality menu) and
 * handles HLS itself via its own built-in videojs-http-streaming tech, which (like hls.js before it)
 * decodes HLS through Media Source Extensions rather than trusting a browser's own HLS claim — that
 * trust is what caused the earlier silent black screen ("source isn't supported"), since some Android
 * browsers report HLS support they don't actually have. One player instance is created once and
 * reused for every channel (re-creating it per channel is unnecessary and leaks DOM listeners). */
var player = null;

function getPlayer() {
  if (!player) {
    player = videojs('video', {
      autoplay: true, controls: true, preload: 'auto', fluid: false,
      // Video.js hides the volume slider behind a hover-to-reveal panel by default, which never
      // opens on a touchscreen (no hover) — inline:false switches it to a tap-to-open vertical
      // slider instead, so volume is actually reachable on a phone or a TV touch remote.
      controlBar: { volumePanel: { inline: false } },
    });
    player.on('error', function () {
      var err = player.error();
      var msg = err && err.message ? err.message : 'the stream could not be played';
      showPlayerError('Could not play this channel (' + msg + '). The server may not support this format, or is blocking this connection.');
    });
    player.on('playing', function () { $('playerHint').textContent = ''; });
  }
  return player;
}

function showPlayerError(msg) {
  $('playerHint').textContent = msg;
}

function playChannel(ch) {
  showScreen('player');
  $('playerTitle').textContent = ch.name || 'Channel';
  $('playerHint').textContent = 'Loading…';
  var url = streamUrl(state.account, ch.stream_id);
  getPlayer().src({ src: url, type: 'application/x-mpegURL' });
  getPlayer().play().catch(function () { /* autoplay can be blocked until a user gesture; the tap/Enter that got us here counts as one on most browsers */ });
}

function stopPlayback() {
  if (player) { try { player.pause(); player.reset(); } catch (e) {} }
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
  if (state.focusGroup === 'nav') {
    var tabs = navFocusables();
    if (e.keyCode === 39) { setFocus(tabs, state.focusIndex + 1); e.preventDefault(); }
    else if (e.keyCode === 37) { setFocus(tabs, state.focusIndex - 1); e.preventDefault(); }
    else if (e.keyCode === 40 && state.activeTab === 'live') {
      state.focusGroup = 'cat'; setFocus(catFocusables(), 0); e.preventDefault();
    } else if (e.keyCode === 13) { selectTab(tabs[state.focusIndex].dataset.tab); }
    return;
  }
  if (state.focusGroup === 'cat') {
    var cats = catFocusables();
    if (e.keyCode === 39) { setFocus(cats, state.focusIndex + 1); e.preventDefault(); }
    else if (e.keyCode === 37) { setFocus(cats, state.focusIndex - 1); e.preventDefault(); }
    else if (e.keyCode === 40) { state.focusGroup = 'channel'; setFocus(channelFocusables(), 0); e.preventDefault(); }
    else if (e.keyCode === 38) { state.focusGroup = 'nav'; setFocus(navFocusables(), 0); e.preventDefault(); }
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
  navFocusables().forEach(function (tab) {
    tab.addEventListener('click', function () { selectTab(tab.dataset.tab); });
  });
  // Touch devices (a phone used to test this, or a TV browser with a touchscreen remote) have no
  // hardware Back key, so give them an on-screen way to leave the player too.
  $('playerBackBtn').addEventListener('click', function () { stopPlayback(); showScreen('channels'); });
  // Big, TV-remote/touch-friendly volume buttons — the control bar's own slider is small and fiddly
  // to hit precisely, especially on a TV remote's D-pad, so these give a simple, large step instead.
  $('volDownBtn').addEventListener('click', function () { if (player) player.volume(Math.max(0, player.volume() - 0.1)); });
  $('volUpBtn').addEventListener('click', function () { if (player) player.volume(Math.min(1, player.volume() + 0.1)); });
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
 * - Player: Video.js + its built-in HLS handling, confirmed working on a real phone browser after
 *   two rounds of fixing how playback decides which path to use (see git history on this file).
 *   Not yet verified on real Tizen/webOS/VIDAA TV hardware — there's none available from here to
 *   test against — but Video.js is a mainstream, widely deployed player so this is lower-risk than
 *   the original native-<video>-only approach was.
 * - CORS: player_api.php calls go straight from the TV browser to your Xtream server. If that server
 *   doesn't send CORS headers, the channel list will fail to load even though the server itself is fine.
 *   <video> playback itself is not subject to the same restriction.
 * - No downloads, casting, Web tab, EPG, or VOD yet — live channels only, by design, for stage 1.
 */
