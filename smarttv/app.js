/* Nova IPTV — Smart TV web app, stage 1 (shared core: Hisense/VIDAA, Samsung/Tizen, LG/webOS).
 * Plain JS, no build step. The one external library is Video.js (loaded from a CDN in index.html),
 * which provides the player itself — control bar and HLS decoding both — see the "Playback" section. */

var STORE_KEY = 'nova_iptv_tv_account'; // holds the whole accounts store now (see "Accounts" section)

var state = {
  screen: 'login',
  account: null,          // the currently active account's creds: { server, user, pass }
  accountsStore: null,    // { accounts: [{id,name,server,user,pass}], activeId } — see loadAccountsStore()
  editingAccountId: null, // set while the account form is editing an existing account; null = adding new

  categories: [], selectedCat: null, channels: [],               // Live TV
  filmCategories: [], selectedFilmCat: null, films: [],          // Films (VOD)
  seriesCategories: [], selectedSeriesCat: null, seriesList: [], // Series
  seriesMode: 'list',       // 'list' (series) | 'episodes' (drilled into one series)
  seriesEpisodes: [],       // flattened [{id, label, container_extension}] for the open series
  filmsLoaded: false, seriesLoaded: false,

  // Search (per tab): null = browsing normally; an array = these are the current search matches,
  // which both rendering and keyboard/tap dispatch read from instead of the normal lists above.
  searchResultsByTab: { live: null, films: null, series: null },
  // Full, uncategorized per-account catalogs, fetched once and cached — the search index.
  fullLiveCache: {}, fullFilmCache: {}, fullSeriesCache: {},

  playback: null, // { title, ext, onFail, tried } for whatever's currently loading/loaded in the player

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
// Films and Series reuse the same .cat-pill/.channel-row classes as Live TV (same look, same key
// handling), so these are scoped to whichever tab is currently visible — otherwise a query would
// also pick up the other tabs' (hidden) rows.
function activeTabView() { return document.querySelector('.tab-view.active'); }
function catFocusables() {
  var v = activeTabView();
  return v ? Array.prototype.slice.call(v.querySelectorAll('.cat-pill')) : [];
}
function channelFocusables() {
  var v = activeTabView();
  return v ? Array.prototype.slice.call(v.querySelectorAll('.channel-row')) : [];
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

function streamUrl(account, streamId, ext) {
  var base = account.server.replace(/\/+$/, '');
  return base + '/live/' + encodeURIComponent(account.user) + '/' + encodeURIComponent(account.pass) +
    '/' + streamId + '.' + (ext || 'm3u8');
}

function movieUrl(account, streamId, ext) {
  var base = account.server.replace(/\/+$/, '');
  return base + '/movie/' + encodeURIComponent(account.user) + '/' + encodeURIComponent(account.pass) +
    '/' + streamId + '.' + (ext || 'mp4');
}

function episodeUrl(account, episodeId, ext) {
  var base = account.server.replace(/\/+$/, '');
  return base + '/series/' + encodeURIComponent(account.user) + '/' + encodeURIComponent(account.pass) +
    '/' + episodeId + '.' + (ext || 'mp4');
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
 * signIn() only validates credentials against the server and, on success, makes them the active
 * account in memory (state.account) — it does NOT touch storage. Storage (adding, editing, switching,
 * deleting saved accounts) is handled separately in the "Accounts" section below, so this one function
 * can be shared by first-time sign-in, auto sign-in on boot, and the Settings tab's add/edit/switch. */
function signIn(account, opts) {
  opts = opts || {};
  var errEl = opts.errorEl || $('loginError');
  if (!opts.silent) errEl.textContent = 'Signing in…';
  return xtreamFetch(apiUrl(account, null, null)).then(function (info) {
    var ok = info && info.user_info && (info.user_info.auth === 1 || info.user_info.status === 'Active');
    if (!ok) {
      if (!opts.silent) errEl.textContent = 'Sign-in refused — check server/username/password.';
      return false;
    }
    state.account = account;
    if (!opts.noLoad) loadCategories();
    return true;
  }).catch(function (err) {
    if (!opts.silent) {
      errEl.textContent = 'Could not reach the server (' + err.message + '). ' +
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
  var creds = { server: server, user: user, pass: pass };
  // noLoad: the account must be pushed into accountsStore.accounts BEFORE loadCategories() runs,
  // since content is now fetched by merging every saved account — calling it any earlier would
  // merge over an accounts list that doesn't contain this (first) account yet.
  signIn(creds, { noLoad: true }).then(function (ok) {
    if (!ok) return;
    var id = 'acc_' + Date.now();
    state.accountsStore.accounts.push({ id: id, name: 'Account 1', server: creds.server, user: creds.user, pass: creds.pass });
    state.accountsStore.activeId = id;
    saveAccountsStore();
    loadCategories();
  });
}

/* ---------- Accounts (multi-account storage for the Settings tab) ---------- */
function loadAccountsStore() {
  var raw = null;
  try { raw = JSON.parse(localStorage.getItem(STORE_KEY) || 'null'); } catch (e) { /* storage may be unavailable */ }
  if (raw && raw.accounts) return raw;
  if (raw && raw.server) {
    // Old single-account shape from before multi-account support — migrate it into the new shape.
    var id = 'acc_' + Date.now();
    return { accounts: [{ id: id, name: 'Account 1', server: raw.server, user: raw.user, pass: raw.pass }], activeId: id };
  }
  return { accounts: [], activeId: null };
}

function saveAccountsStore() {
  try { localStorage.setItem(STORE_KEY, JSON.stringify(state.accountsStore)); } catch (e) { /* storage may be unavailable */ }
}

function getAccountById(id) {
  var found = null;
  state.accountsStore.accounts.forEach(function (a) { if (a.id === id) found = a; });
  return found;
}

function getActiveAccount() {
  return state.accountsStore.activeId ? getAccountById(state.accountsStore.activeId) : null;
}

function renderAccountList() {
  var list = $('accountList');
  list.innerHTML = '';
  // All saved accounts are merged together in Live TV/Films/Series (like the Android app) — there's
  // no single "active" account to switch to, so every account here just gets Edit and Delete.
  state.accountsStore.accounts.forEach(function (a) {
    var row = document.createElement('div');
    row.className = 'account-row';
    var info = document.createElement('div');
    info.className = 'acc-info';
    info.innerHTML = '<div class="acc-name">' + (a.name || 'Account') +
      '</div><div class="acc-server">' + a.server + ' &middot; ' + a.user + '</div>';
    var actions = document.createElement('div');
    actions.className = 'acc-actions';
    var editBtn = document.createElement('div');
    editBtn.className = 'btn'; editBtn.textContent = 'Edit';
    editBtn.addEventListener('click', function () { openAccountForm(a.id); });
    var delBtn = document.createElement('div');
    delBtn.className = 'btn'; delBtn.textContent = 'Delete';
    delBtn.addEventListener('click', function () { deleteAccount(a.id); });
    actions.appendChild(editBtn); actions.appendChild(delBtn);
    row.appendChild(info); row.appendChild(actions);
    list.appendChild(row);
  });
  if (!state.accountsStore.accounts.length) {
    list.innerHTML = '<div class="placeholder">No accounts yet — add one below.</div>';
  }
}

// Called after any account is added, edited or removed — since every tab's content is a merge of
// every account, a change to the account list means Live/Films/Series all need fresh data.
function refreshAllContent() {
  state.filmsLoaded = false; state.seriesLoaded = false;
  state.fullLiveCache = {}; state.fullFilmCache = {}; state.fullSeriesCache = {};
  state.searchResultsByTab = { live: null, films: null, series: null };
  loadCategories();
  if (state.activeTab === 'films') { state.filmsLoaded = true; loadFilmCategories(); }
  if (state.activeTab === 'series') { state.seriesLoaded = true; loadSeriesCategories(); }
}

function openAccountForm(editId) {
  state.editingAccountId = editId || null;
  var account = editId ? getAccountById(editId) : null;
  $('accFormTitle').textContent = editId ? 'Edit account' : 'Add account';
  $('accName').value = account ? account.name : '';
  $('accServer').value = account ? account.server : '';
  $('accUser').value = account ? account.user : '';
  $('accPass').value = account ? account.pass : '';
  $('accFormError').textContent = '';
  $('accountForm').classList.remove('hidden');
}

function closeAccountForm() {
  $('accountForm').classList.add('hidden');
  state.editingAccountId = null;
}

function saveAccountForm() {
  var name = $('accName').value.trim() || 'Account';
  var server = $('accServer').value.trim();
  var user = $('accUser').value.trim();
  var pass = $('accPass').value.trim();
  var errEl = $('accFormError');
  if (!server || !user || !pass) { errEl.textContent = 'Enter server, username and password.'; return; }
  var creds = { server: server, user: user, pass: pass };
  errEl.textContent = 'Checking…';
  signIn(creds, { silent: true, noLoad: true }).then(function (ok) {
    if (!ok) { errEl.textContent = 'Sign-in refused — check server/username/password.'; return; }
    if (state.editingAccountId) {
      var existing = getAccountById(state.editingAccountId);
      existing.name = name; existing.server = server; existing.user = user; existing.pass = pass;
    } else {
      var id = 'acc_' + Date.now();
      state.accountsStore.accounts.push({ id: id, name: name, server: server, user: user, pass: pass });
      if (!state.accountsStore.activeId) state.accountsStore.activeId = id; // kept for legacy compatibility only
    }
    saveAccountsStore();
    renderAccountList();
    closeAccountForm();
    refreshAllContent();
  });
}

function deleteAccount(id) {
  var a = getAccountById(id);
  if (!a || !confirm('Remove "' + a.name + '" (' + a.server + ')? This can\u2019t be undone.')) return;
  state.accountsStore.accounts = state.accountsStore.accounts.filter(function (acc) { return acc.id !== id; });
  if (state.accountsStore.activeId === id) {
    var next = state.accountsStore.accounts[0];
    state.accountsStore.activeId = next ? next.id : null;
  }
  saveAccountsStore();
  renderAccountList();
  refreshAllContent();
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
  if (name === 'films' && !state.filmsLoaded) { state.filmsLoaded = true; loadFilmCategories(); }
  if (name === 'series' && !state.seriesLoaded) { state.seriesLoaded = true; loadSeriesCategories(); }
  if (name === 'settings') renderAccountList();

  if (name === 'live') {
    state.focusGroup = 'cat';
    setFocus(catFocusables(), 0);
  } else {
    state.focusGroup = 'nav';
    setFocus(navFocusables(), navFocusables().map(function (t) { return t.dataset.tab; }).indexOf(name));
  }
}

/* ---------- Merged multi-account content (Live TV / Films / Series) ----------
 * Like the Android app, every saved account's content is merged together rather than switching
 * between one "active" account at a time: categories from every account appear in the same row
 * (labelled "AccountName · CategoryName" once there's more than one account), and each item
 * (channel/film/series) carries its own __account so playback/search always use the right creds —
 * state.account is no longer used for content, only kept for backward compatibility elsewhere. */
function allAccounts() { return state.accountsStore.accounts; }

function fetchAllAccounts(action, extra) {
  // Fetches the same action from every account in parallel and merges the results, tagging each
  // with which account it came from. A single account's failure doesn't block the others.
  return Promise.all(allAccounts().map(function (acc) {
    return xtreamFetch(apiUrl(acc, action, extra)).then(function (items) {
      return (items || []).map(function (it) { it.__account = acc; return it; });
    }).catch(function () { return []; });
  })).then(function (lists) { return [].concat.apply([], lists); });
}

/* ---------- Live TV ---------- */
function loadCategories() {
  showScreen('channels');
  $('statusLine').textContent = 'Loading categories…';
  fetchAllAccounts('get_live_categories', null).then(function (cats) {
    state.categories = cats;
    renderCategories();
    if (state.categories.length) selectCategory(state.categories[0]);
    else $('statusLine').textContent = 'No live categories on any account.';
  });
}

// Shared by Live TV/Films/Series category rows: groups a flat, account-tagged category array into
// one visual section per account (so it's obvious which server each category belongs to, instead of
// one long row of "AccountName · CategoryName" pills — that concatenation is also what caused the
// garbled/overlapping text some users reported, since mixing a bidi script like Arabic into one run
// of Latin text can make a browser visually reorder the two; separate elements avoid that entirely).
// dataset.idx is kept relative to the ORIGINAL flat array (categories[idx]) so catEnter()/arrow-key
// navigation still index correctly regardless of how pills are grouped on screen.
function groupByAccount(categories) {
  var order = [];
  var byId = {};
  categories.forEach(function (c, idx) {
    var aid = c.__account.id;
    if (!byId[aid]) { byId[aid] = { account: c.__account, entries: [] }; order.push(aid); }
    byId[aid].entries.push({ cat: c, idx: idx });
  });
  return order.map(function (aid) { return byId[aid]; });
}

function renderCategoryGroups(container, categories, selected, onSelect) {
  container.innerHTML = '';
  var groups = groupByAccount(categories);
  var multi = groups.length > 1;
  groups.forEach(function (g) {
    var groupEl = document.createElement('div');
    groupEl.className = 'cat-group';
    if (multi) {
      var label = document.createElement('div');
      label.className = 'cat-group-label';
      label.textContent = g.account.name;
      groupEl.appendChild(label);
    }
    var pillsEl = document.createElement('div');
    pillsEl.className = 'cat-group-pills';
    g.entries.forEach(function (entry) {
      var pill = document.createElement('div');
      pill.className = 'cat-pill' + (entry.cat === selected ? ' selected' : '');
      pill.textContent = entry.cat.category_name;
      pill.dataset.idx = entry.idx;
      pill.addEventListener('click', function () { onSelect(entry.idx); });
      pillsEl.appendChild(pill);
    });
    groupEl.appendChild(pillsEl);
    container.appendChild(groupEl);
  });
}

function renderCategories() {
  renderCategoryGroups($('catRow'), state.categories, state.selectedCat, function (idx) {
    state.focusGroup = 'cat';
    setFocus(catFocusables(), idx);
    selectCategory(state.categories[idx]);
  });
}

function selectCategory(cat) {
  state.selectedCat = cat;
  state.searchResultsByTab.live = null;
  renderCategories();
  $('statusLine').textContent = 'Loading channels…';
  xtreamFetch(apiUrl(cat.__account, 'get_live_streams', '&category_id=' + encodeURIComponent(cat.category_id)))
    .then(function (streams) {
      state.channels = (streams || []).map(function (ch) { ch.__account = cat.__account; return ch; });
      renderChannels();
      $('statusLine').textContent = state.channels.length + ' channel(s)';
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), 0);
    }).catch(function (err) {
      $('statusLine').textContent = 'Could not load channels (' + err.message + ').';
    });
}

function renderChannels() {
  renderItemRows($('channelList'), state.channels, function (ch) { return ch.name || 'Channel'; }, playChannel);
}

function playChannel(ch) {
  playItem(streamUrl(ch.__account, ch.stream_id), ch.name || 'Channel', 'm3u8');
}

/* ---------- Films (VOD) ---------- */
function loadFilmCategories() {
  $('filmStatusLine').textContent = 'Loading categories…';
  fetchAllAccounts('get_vod_categories', null).then(function (cats) {
    state.filmCategories = cats;
    renderFilmCategories();
    if (state.filmCategories.length) selectFilmCategory(state.filmCategories[0]);
    else $('filmStatusLine').textContent = 'No film categories on any account.';
  });
}

function renderFilmCategories() {
  renderCategoryGroups($('filmCatRow'), state.filmCategories, state.selectedFilmCat, function (idx) {
    state.focusGroup = 'cat';
    setFocus(catFocusables(), idx);
    selectFilmCategory(state.filmCategories[idx]);
  });
}

function selectFilmCategory(cat) {
  state.selectedFilmCat = cat;
  state.searchResultsByTab.films = null;
  renderFilmCategories();
  $('filmStatusLine').textContent = 'Loading films…';
  xtreamFetch(apiUrl(cat.__account, 'get_vod_streams', '&category_id=' + encodeURIComponent(cat.category_id)))
    .then(function (items) {
      state.films = (items || []).map(function (f) { f.__account = cat.__account; return f; });
      renderFilmList();
      $('filmStatusLine').textContent = state.films.length + ' film(s)';
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), 0);
    }).catch(function (err) {
      $('filmStatusLine').textContent = 'Could not load films (' + err.message + ').';
    });
}

function renderFilmList() {
  renderItemRows($('filmList'), state.films, function (f) { return f.name || 'Film'; }, playVod);
}

function playVod(f) {
  state.playback = null; // fresh item — don't carry over another item's tried-formats list
  var chain = vodFormatChain(f.container_extension);
  attemptVodFormat(function (ext) { return movieUrl(f.__account, f.stream_id, ext); }, f.name || 'Film', chain, 0);
}

/* ---------- Series — categories, then series, then (one level deeper) episodes ---------- */
function loadSeriesCategories() {
  $('seriesStatusLine').textContent = 'Loading categories…';
  fetchAllAccounts('get_series_categories', null).then(function (cats) {
    state.seriesCategories = cats;
    renderSeriesCategories();
    if (state.seriesCategories.length) selectSeriesCategory(state.seriesCategories[0]);
    else $('seriesStatusLine').textContent = 'No series categories on any account.';
  });
}

function renderSeriesCategories() {
  renderCategoryGroups($('seriesCatRow'), state.seriesCategories, state.selectedSeriesCat, function (idx) {
    state.focusGroup = 'cat';
    setFocus(catFocusables(), idx);
    selectSeriesCategory(state.seriesCategories[idx]);
  });
}

function selectSeriesCategory(cat) {
  state.selectedSeriesCat = cat;
  state.seriesMode = 'list';
  state.searchResultsByTab.series = null;
  renderSeriesCategories();
  $('seriesStatusLine').textContent = 'Loading series…';
  xtreamFetch(apiUrl(cat.__account, 'get_series', '&category_id=' + encodeURIComponent(cat.category_id)))
    .then(function (items) {
      state.seriesList = (items || []).map(function (s) { s.__account = cat.__account; return s; });
      renderSeriesList();
      $('seriesStatusLine').textContent = state.seriesList.length + ' series';
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), 0);
    }).catch(function (err) {
      $('seriesStatusLine').textContent = 'Could not load series (' + err.message + ').';
    });
}

function renderSeriesList() {
  renderItemRows($('seriesList'), state.seriesList, function (s) { return s.name || 'Series'; }, openSeries);
}

function openSeries(s) {
  $('seriesStatusLine').textContent = 'Loading episodes…';
  xtreamFetch(apiUrl(s.__account, 'get_series_info', '&series_id=' + encodeURIComponent(s.series_id)))
    .then(function (info) {
      var flat = [];
      var seasons = (info && info.episodes) || {};
      Object.keys(seasons).forEach(function (seasonNum) {
        (seasons[seasonNum] || []).forEach(function (ep) {
          flat.push({
            id: ep.id,
            ext: (ep.container_extension || 'mp4'),
            label: 'S' + seasonNum + ' E' + (ep.episode_num || '?') + ' — ' + (ep.title || s.name),
            __account: s.__account,
          });
        });
      });
      state.seriesEpisodes = flat;
      state.seriesMode = 'episodes';
      state.searchResultsByTab.series = null; // opening a series (from search or browsing) returns to normal list-shaped nav
      renderEpisodeList(s.name);
      $('seriesStatusLine').textContent = flat.length + ' episode(s)';
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), 0);
    }).catch(function (err) {
      $('seriesStatusLine').textContent = 'Could not load episodes (' + err.message + ').';
    });
}

function renderEpisodeList(seriesName) {
  var list = $('seriesList');
  list.innerHTML = '';
  var back = document.createElement('div');
  back.className = 'channel-row back-row';
  back.textContent = '← Back to ' + (seriesName || 'series');
  back.addEventListener('click', function () { backToSeriesList(); });
  list.appendChild(back);
  state.seriesEpisodes.forEach(function (ep, i) {
    var row = document.createElement('div');
    row.className = 'channel-row';
    row.innerHTML = '<span class="channel-num">' + (i + 1) + '</span><span>' + ep.label + '</span>';
    row.addEventListener('click', function () {
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), i + 1);
      playEpisode(ep);
    });
    list.appendChild(row);
  });
}

function backToSeriesList() {
  state.seriesMode = 'list';
  renderSeriesList();
  state.focusGroup = 'channel';
  setFocus(channelFocusables(), 0);
}

// Dispatches a channel-row "Enter"/tap to whichever tab is active — Live plays a channel directly;
// Films plays a movie directly; Series is one level deeper (a tap either opens a series' episodes,
// or — once inside — plays an episode, with the first row being "back to series").
function seriesRowEnter(idx) {
  if (state.seriesMode === 'list') { var s = state.seriesList[idx]; if (s) openSeries(s); }
  else if (idx === 0) { backToSeriesList(); }
  else { var ep = state.seriesEpisodes[idx - 1]; if (ep) playEpisode(ep); }
}

function playEpisode(ep) {
  state.playback = null; // fresh item — don't carry over another item's tried-formats list
  var chain = vodFormatChain(ep.ext);
  attemptVodFormat(function (ext) { return episodeUrl(ep.__account, ep.id, ext); }, ep.label, chain, 0);
}

// Shared row renderer for Live/Films/Series' normal (non-search) item lists.
function renderItemRows(listEl, items, labelFn, onOpen) {
  listEl.innerHTML = '';
  items.forEach(function (it, i) {
    var row = document.createElement('div');
    row.className = 'channel-row';
    row.innerHTML = '<span class="channel-num">' + (i + 1) + '</span><span>' + labelFn(it) + '</span>';
    row.addEventListener('click', function () {
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), i);
      onOpen(it);
    });
    listEl.appendChild(row);
  });
}

/* ---------- Search — searches every account's full catalog for the active tab, merged ----------
 * Xtream panels return every item for an account when get_live_streams/get_vod_streams/get_series
 * is called WITHOUT a category_id, so that's fetched once per account (cached) and used as the
 * search index — cheaper than re-fetching on every keystroke, and matches the Android app's
 * "search looks in all of them" behaviour. */
var SEARCH_CONFIG = {
  live: { action: 'get_live_streams', cache: 'fullLiveCache', status: 'statusLine', list: 'channelList', onOpen: playChannel },
  films: { action: 'get_vod_streams', cache: 'fullFilmCache', status: 'filmStatusLine', list: 'filmList', onOpen: playVod },
  series: { action: 'get_series', cache: 'fullSeriesCache', status: 'seriesStatusLine', list: 'seriesList', onOpen: openSeries },
};

function getFullList(cacheName, action, account) {
  var cache = state[cacheName];
  if (cache[account.id]) return Promise.resolve(cache[account.id]);
  return xtreamFetch(apiUrl(account, action, null)).then(function (items) {
    var list = (items || []).map(function (it) { it.__account = account; return it; });
    cache[account.id] = list;
    return list;
  }).catch(function () { return []; });
}

function runSearch(tab, query) {
  if (!query) { restoreNormalView(tab); return; }
  var cfg = SEARCH_CONFIG[tab];
  $(cfg.status).textContent = 'Searching…';
  Promise.all(allAccounts().map(function (acc) { return getFullList(cfg.cache, cfg.action, acc); }))
    .then(function (lists) {
      var all = [].concat.apply([], lists);
      var q = query.toLowerCase();
      var matches = all.filter(function (it) { return (it.name || '').toLowerCase().indexOf(q) !== -1; });
      state.searchResultsByTab[tab] = matches;
      var multi = allAccounts().length > 1;
      renderItemRows($(cfg.list), matches, function (it) {
        return (multi ? '[' + it.__account.name + '] ' : '') + (it.name || '');
      }, cfg.onOpen);
      $(cfg.status).textContent = matches.length + ' result(s) for "' + query + '"';
      state.focusGroup = 'channel';
      setFocus(channelFocusables(), 0);
    });
}

function restoreNormalView(tab) {
  state.searchResultsByTab[tab] = null;
  if (tab === 'live' && state.selectedCat) selectCategory(state.selectedCat);
  else if (tab === 'films' && state.selectedFilmCat) selectFilmCategory(state.selectedFilmCat);
  else if (tab === 'series' && state.selectedSeriesCat) selectSeriesCategory(state.selectedSeriesCat);
}

/* ---------- Playback ----------
 * Video.js is the player: it gives a full control bar (seek, volume, fullscreen, quality menu) and
 * handles HLS itself via its own built-in videojs-http-streaming tech, which (like hls.js before it)
 * decodes HLS through Media Source Extensions rather than trusting a browser's own HLS claim — that
 * trust is what caused the earlier silent black screen ("source isn't supported"), since some Android
 * browsers report HLS support they don't actually have. One player instance is created once and
 * reused for every channel (re-creating it per channel is unnecessary and leaks DOM listeners).
 *
 * Known streaming formats handled:
 *  - HLS (.m3u8)           -> Video.js's own VHS tech (MSE-based, works regardless of native claims)
 *  - DASH (.mpd)           -> videojs-contrib-dash, if an account ever serves it (Xtream rarely does)
 *  - Progressive MP4/MKV   -> Video.js's default native <video> playback
 *  - Raw MPEG-TS (.ts)     -> mpegts.js, attached directly to Video.js's underlying <video> element,
 *                             since browsers cannot play a raw continuous .ts byte stream natively —
 *                             it needs its own MSE demuxer, separate from the HLS (segmented) tech.
 * None of these change what a browser's decoder can actually decode (H.264/AAC etc.) — a channel that
 * fails in every format below is using a codec no browser-based player can ever play; see
 * classifyPlaybackError(). */
var player = null;
var mpegtsPlayer = null; // active only while playing a raw .ts source; null otherwise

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
      handlePlaybackFailure(classifyPlaybackError(err && err.code, err && err.message));
    });
    player.on('playing', function () { $('playerHint').textContent = ''; });
  }
  return player;
}

function destroyMpegts() {
  if (mpegtsPlayer) {
    try { mpegtsPlayer.unload(); mpegtsPlayer.detachMediaElement(); mpegtsPlayer.destroy(); } catch (e) { /* best-effort cleanup */ }
    mpegtsPlayer = null;
  }
}

function showPlayerError(msg) {
  $('playerHint').textContent = msg;
}

// Turns a raw MediaError code / hls-style message into a plain-language reason, so the person can
// tell a genuinely broken channel (provider-side codec issue) from a network/server problem.
function classifyPlaybackError(code, rawMsg) {
  if (code === 2) return { network: true, text: 'could not reach or load the stream (network or server issue)' };
  if (code === 3) return { network: false, text: "this device's browser can't decode this stream's video or audio codec" };
  if (code === 4) return { network: false, text: "the server's format for this channel isn't supported by this browser" };
  return { network: false, text: rawMsg || 'the stream could not be played' };
}

// Called whenever the current playback attempt fails. If the caller supplied a fallback (another
// format worth trying for this same item), run it instead of showing an error straight away.
function handlePlaybackFailure(reason) {
  var cb = state.playback && state.playback.onFail;
  state.playback.onFail = null; // a fallback attempt gets exactly one more try, not an infinite loop
  if (cb) { cb(reason); return; }
  var triedList = (state.playback && state.playback.tried) || [];
  var triedNote = triedList.length > 1 ? ' Tried: ' + triedList.join(', ') + '.' : '';
  showPlayerError('Could not play "' + (state.playback ? state.playback.title : 'this') + '" — ' + reason.text + '.' + triedNote +
    (reason.network ? '' : ' This is almost always the provider\u2019s stream, not the app — no browser-based player can decode a codec the browser itself lacks.'));
}

// Shared by Live TV (HLS/.m3u8 or raw .ts), Films and Series (usually .mp4/.mkv, occasionally .m3u8
// or .mpd) — the mime type is guessed from the file extension Xtream reports, since Video.js needs
// that to pick the right internal tech (VHS for HLS, contrib-dash for DASH, native for everything
// else). Raw .ts is handled separately in playItem() since it needs mpegts.js, not a Video.js src.
function guessMimeType(ext) {
  if (ext === 'm3u8') return 'application/x-mpegURL';
  if (ext === 'mpd') return 'application/dash+xml';
  if (ext === 'mkv') return 'video/x-matroska';
  return 'video/mp4';
}

// opts.onFail (optional): called instead of showing an error if this attempt fails, so a caller can
// retry the same item in a different format (see attemptLiveFormats below).
function playItem(url, title, ext, opts) {
  opts = opts || {};
  showScreen('player');
  $('playerTitle').textContent = title || 'Playing';
  $('playerHint').textContent = 'Loading…';
  var tried = ((state.playback && state.playback.tried) || []).concat([ext]);
  state.playback = { title: title, ext: ext, onFail: opts.onFail, tried: tried };

  if (ext === 'ts') {
    destroyMpegts();
    if (!window.mpegts || !mpegts.isSupported()) {
      handlePlaybackFailure({ network: false, text: 'this browser cannot play raw MPEG-TS streams' });
      return;
    }
    var videoEl = getPlayer().tech({ IWillNotUseThisInPlugins: true }).el();
    mpegtsPlayer = mpegts.createPlayer({ type: 'mpegts', isLive: true, url: url });
    mpegtsPlayer.attachMediaElement(videoEl);
    mpegtsPlayer.on(mpegts.Events.ERROR, function (type, details) {
      handlePlaybackFailure({ network: /network/i.test(type), text: 'raw MPEG-TS playback failed (' + type + (details ? ': ' + details : '') + ')' });
    });
    mpegtsPlayer.load();
    mpegtsPlayer.play();
    return;
  }

  destroyMpegts(); // leaving a .ts attempt — release mpegts.js's hold on the <video> element first
  getPlayer().src({ src: url, type: guessMimeType(ext) });
  getPlayer().play().catch(function () { /* autoplay can be blocked until a user gesture; the tap/Enter that got us here counts as one on most browsers */ });
}

// Live channels get a fallback chain: try HLS first (what almost every panel serves correctly), then
// fall back to the raw MPEG-TS endpoint the same stream_id usually also has — some panels' HLS
// repackaging is broken for a specific channel while the raw feed still works (and vice versa).
var LIVE_FORMAT_CHAIN = ['m3u8', 'ts'];
function playChannel(ch) {
  state.playback = null; // fresh item — don't carry over a previous (different) channel's tried-formats list
  attemptLiveFormat(ch, 0);
}
function attemptLiveFormat(ch, formatIdx) {
  if (formatIdx >= LIVE_FORMAT_CHAIN.length) { handlePlaybackFailure({ network: false, text: 'every known format failed' }); return; }
  var ext = LIVE_FORMAT_CHAIN[formatIdx];
  playItem(streamUrl(ch.__account, ch.stream_id, ext), ch.name || 'Channel', ext, {
    onFail: function () { attemptLiveFormat(ch, formatIdx + 1); },
  });
}

// Films/Series get the same idea as Live TV: Xtream reports one container extension per item (e.g.
// "mkv"), but the same stream_id usually also answers to other extensions, often transcoded/remuxed
// on the fly by the panel — so if the reported container fails (a common one: the browser simply
// can't decode MKV's codec even though the container itself is fine), retry with the usual
// alternates before giving up. The reported extension is always tried first since it's the most
// likely to be correct.
function vodFormatChain(primaryExt) {
  var chain = [primaryExt || 'mp4'];
  ['mp4', 'mkv', 'm3u8', 'ts'].forEach(function (e) { if (chain.indexOf(e) === -1) chain.push(e); });
  return chain;
}
function attemptVodFormat(urlFn, title, chain, idx) {
  if (idx >= chain.length) { handlePlaybackFailure({ network: false, text: 'every known format failed' }); return; }
  var ext = chain[idx];
  playItem(urlFn(ext), title, ext, {
    onFail: function () { attemptVodFormat(urlFn, title, chain, idx + 1); },
  });
}

function stopPlayback() {
  destroyMpegts();
  if (player) { try { player.pause(); player.reset(); } catch (e) {} }
  state.playback = null;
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

// Live/Films/Series all share the same cat-row → channel-row → Enter shape, so Enter's actual
// effect is dispatched by which tab is active (Settings has no D-pad content nav — tap/click only
// for now, since its account list/form is a different shape than a simple category+list).
// catId here is actually an index into the active tab's categories array (state.categories /
// filmCategories / seriesCategories — see renderCategories' dataset.idx), since categories are now
// merged-account objects rather than plain string ids.
function catEnter(idx) {
  if (state.activeTab === 'films') selectFilmCategory(state.filmCategories[idx]);
  else if (state.activeTab === 'series') selectSeriesCategory(state.seriesCategories[idx]);
  else selectCategory(state.categories[idx]);
}

function itemEnter(idx) {
  var tab = state.activeTab;
  var results = state.searchResultsByTab[tab];
  if (results) {
    var hit = results[idx];
    if (!hit) return;
    if (tab === 'films') playVod(hit);
    else if (tab === 'series') openSeries(hit);
    else playChannel(hit);
    return;
  }
  if (tab === 'films') { var f = state.films[idx]; if (f) playVod(f); }
  else if (tab === 'series') { seriesRowEnter(idx); }
  else { var ch = state.channels[idx]; if (ch) playChannel(ch); }
}

function onChannelsKey(e) {
  if (state.focusGroup === 'nav') {
    var tabs = navFocusables();
    if (e.keyCode === 39) { setFocus(tabs, state.focusIndex + 1); e.preventDefault(); }
    else if (e.keyCode === 37) { setFocus(tabs, state.focusIndex - 1); e.preventDefault(); }
    else if (e.keyCode === 40 && (state.activeTab === 'live' || state.activeTab === 'films' || state.activeTab === 'series')) {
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
    else if (e.keyCode === 13) { catEnter(parseInt(cats[state.focusIndex].dataset.idx, 10)); }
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
    itemEnter(state.focusIndex);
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

/* ---------- AI Live Subtitles (experimental) ----------
 * Step 1 only, per plan: a standalone connectivity test, not the real feature yet. It answers one
 * question in isolation — can this browser reach Groq's API directly with no server in between? —
 * using a short MICROPHONE clip rather than the channel's own audio, specifically so a failure here
 * can only mean one thing (Groq's CORS policy), not get tangled up with the separate, still-untested
 * question of whether a channel's cross-origin audio can even be captured via Web Audio API at all.
 * The key lives only in this browser's localStorage — never sent anywhere but directly to Groq,
 * never written to the project doc or any file in this repo. */
var GROQ_KEY_STORAGE = 'novaiptv_groq_key';

function loadGroqKey() {
  try { return localStorage.getItem(GROQ_KEY_STORAGE) || ''; } catch (e) { return ''; }
}
function saveGroqKey(key) {
  try { localStorage.setItem(GROQ_KEY_STORAGE, key); } catch (e) { /* storage unavailable — key just won't persist */ }
}
function renderGroqKeyStatus() {
  var key = loadGroqKey();
  $('groqKeyStatus').textContent = key ? 'Key saved (ending …' + key.slice(-4) + ').' : 'No key saved yet.';
}

function testGroqConnection() {
  var key = loadGroqKey();
  var resultEl = $('groqTestResult');
  if (!key) { resultEl.textContent = 'Save a Groq API key above first.'; return; }
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    resultEl.textContent = 'This browser doesn\u2019t support microphone capture (getUserMedia unavailable).';
    return;
  }
  resultEl.textContent = 'Requesting microphone permission\u2026';
  navigator.mediaDevices.getUserMedia({ audio: true }).then(function (stream) {
    var mimeType = ['audio/webm;codecs=opus', 'audio/webm', 'audio/ogg;codecs=opus'].filter(function (t) {
      return window.MediaRecorder && MediaRecorder.isTypeSupported(t);
    })[0];
    if (!mimeType) {
      stream.getTracks().forEach(function (t) { t.stop(); });
      resultEl.textContent = 'This browser\u2019s MediaRecorder doesn\u2019t support a usable audio format.';
      return;
    }
    var recorder = new MediaRecorder(stream, { mimeType: mimeType });
    var chunks = [];
    recorder.ondataavailable = function (e) { if (e.data && e.data.size) chunks.push(e.data); };
    recorder.onstop = function () {
      stream.getTracks().forEach(function (t) { t.stop(); });
      var blob = new Blob(chunks, { type: mimeType });
      resultEl.textContent = 'Recorded ' + Math.round(blob.size / 1024) + 'KB — sending to Groq\u2026';
      var form = new FormData();
      form.append('file', blob, 'test.webm');
      form.append('model', 'whisper-large-v3-turbo');
      fetch('https://api.groq.com/openai/v1/audio/translations', {
        method: 'POST',
        headers: { Authorization: 'Bearer ' + key },
        body: form,
      }).then(function (res) {
        return res.json().then(function (data) { return { ok: res.ok, status: res.status, data: data }; });
      }).then(function (r) {
        if (r.ok) {
          resultEl.textContent = '\u2705 Groq reached successfully. Transcribed/translated text: "' + (r.data.text || '(empty — clip was probably just silence, but the connection itself worked)') + '"';
        } else {
          resultEl.textContent = '\u274c Groq responded with an error (HTTP ' + r.status + '): ' + (r.data && r.data.error && r.data.error.message ? r.data.error.message : JSON.stringify(r.data));
        }
      }).catch(function (err) {
        // A generic network-level failure here (rather than an HTTP error response) is the classic
        // signature of a CORS block — the browser refuses to hand back ANY detail in that case, so
        // this is as precise as the message can honestly get.
        resultEl.textContent = '\u274c Could not reach Groq at all (' + (err && err.message ? err.message : 'network error') +
          '). This is the typical signature of the browser blocking the request for CORS reasons — if so, direct browser calls to Groq aren\u2019t possible and we\u2019d need a small proxy instead.';
      });
    };
    recorder.start();
    resultEl.textContent = 'Recording 4 seconds from your microphone\u2026 say something!';
    setTimeout(function () { recorder.stop(); }, 4000);
  }).catch(function (err) {
    resultEl.textContent = 'Microphone permission was not granted (' + (err && err.message ? err.message : 'denied') + ').';
  });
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

  state.accountsStore = loadAccountsStore();
  var active = getActiveAccount();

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
  $('addAccountBtn').addEventListener('click', function () { openAccountForm(null); });
  $('accCancelBtn').addEventListener('click', closeAccountForm);
  $('accSaveBtn').addEventListener('click', saveAccountForm);

  renderGroqKeyStatus();
  $('saveGroqKeyBtn').addEventListener('click', function () {
    saveGroqKey($('groqKeyInput').value.trim());
    renderGroqKeyStatus();
    $('groqTestResult').textContent = '';
  });
  $('testGroqBtn').addEventListener('click', testGroqConnection);

  // Search — debounced so it doesn't hammer every account's server on every keystroke.
  [['liveSearch', 'live'], ['filmSearch', 'films'], ['seriesSearch', 'series']].forEach(function (pair) {
    var timer = null;
    $(pair[0]).addEventListener('input', function () {
      var el = this;
      clearTimeout(timer);
      timer = setTimeout(function () { runSearch(pair[1], el.value.trim()); }, 350);
    });
  });

  // Clear (✕) and Paste (📋) buttons on every text field — typing a server URL by hand on a TV
  // remote or a phone keyboard is painful, and a stray keyboard autocomplete/autofill suggestion
  // can leave text a plain backspace won't fully remove, so Clear always force-empties the field.
  document.querySelectorAll('.field-btn').forEach(function (btn) {
    var target = $(btn.dataset.target);
    if (!target) return;
    btn.addEventListener('click', function () {
      if (btn.dataset.action === 'clear') {
        target.value = '';
        target.focus();
      } else if (btn.dataset.action === 'paste') {
        if (!navigator.clipboard || !navigator.clipboard.readText) {
          target.focus();
          alert('This browser won\u2019t allow pasting via a button — long-press the field and use Paste instead.');
          return;
        }
        navigator.clipboard.readText().then(function (text) {
          target.value = text;
        }).catch(function () {
          target.focus();
          alert('Couldn\u2019t read the clipboard — your browser may need permission, or there\u2019s nothing copied. Try long-pressing the field and choosing Paste instead.');
        });
      }
    });
  });

  // Auto sign-in with the saved (active) account, so you land straight on the channel list instead
  // of retyping it every time — the sign-in screen is still there if it fails or nothing's saved yet.
  if (active) {
    $('loginError').textContent = 'Signing in…';
    signIn({ server: active.server, user: active.user, pass: active.pass }, { silent: true }).then(function (ok) {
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
 *   doesn't send CORS headers, content will fail to load even though the server itself is fine.
 *   <video> playback itself is not subject to the same restriction.
 * - Films/Series are built on the same Xtream actions as Android (get_vod_streams, get_series_info,
 *   etc), flattening every season into one episode list per series rather than a season picker —
 *   simpler, untested against a real multi-season account.
 * - Settings supports add/edit/delete/switch between multiple saved accounts, each re-validated by
 *   signing in before it's saved. No D-pad navigation inside Settings yet (tap/click only) — getting
 *   there needs its own focus model, different enough from the simple cat-row/list shape elsewhere.
 * - Still not built: downloads (would be resume-position-only — a browser tab can't really download
 *   files in the background like the Android app does), casting, the Web tab, EPG.
 */
