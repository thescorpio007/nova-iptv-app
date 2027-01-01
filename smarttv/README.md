# Nova IPTV — Smart TV app (stage 1)

One shared web app (`core/`), reused on three smart TV platforms. The Android phone app is
completely separate and untouched by anything in this folder.

## What stage 1 does
Sign in with your existing Xtream account, see live channels by category, play one with the
remote's arrow keys + OK, Back returns to the list. No downloads, casting, Web tab, EPG or
VOD yet — those come in a later stage once live playback is confirmed working on real hardware.

## Folders
- `core/` — the actual app (`index.html`, `app.js`, `style.css`). Edit here.
- `tizen/` — a copy of `core/` plus `config.xml` + `icon.png`, ready to open in Samsung's
  Tizen Studio.
- `webos/` — a copy of `core/` plus `appinfo.json` + `icon.png`, ready to package with LG's
  webOS CLI.
- `sync-core.sh` — run this after any edit to `core/`, before packaging Tizen or webOS (they
  each need their own self-contained copy to be zipped).

## Installing on each TV

### Hisense (VIDAA) — the one that's ready to use right now
1. One-time setup (done once, see "GitHub Pages" below): the web app is hosted at
   `https://thescorpio007.github.io/nova-iptv-app/smarttv/`.
2. On the TV remote: open the built-in browser, go to that address.
3. Use the browser's own "Add to Home Screen" / pin option to create a launcher tile.
4. Whether that pin option is actually offered depends on your TV's exact VIDAA firmware —
   this needs confirming on your real TV.

### Samsung (Tizen)
1. Install Samsung's free Tizen Studio on a PC (https://developer.tizen.org/development/tizen-studio).
2. On the TV: Settings → About → Developer Mode on, enter your PC's IP, TV reboots.
3. In Tizen Studio: open the `tizen/` folder as a Tizen Web project, "Build Signed Package"
   (it creates a free debug certificate for you the first time), then Run on the connected TV
   device (or `sdb install NovaIPTVTV.wgt` from the command line).
4. I can't do this signing/packaging step from this sandboxed environment — it needs Tizen
   Studio's own certificate tooling, which only runs as a desktop GUI. Everything up to the
   `tizen/` project folder is ready; this last step is yours to run once you have a Samsung TV.

### LG (webOS)
1. Install the free "LG Developer Mode" app from the LG Content Store on the TV, sign in with
   a free LG Developer account, turn Dev Mode on — it shows the TV's IP + a passphrase.
2. Install LG's webOS CLI on a PC (`ares-setup-device` to register the TV, then from the
   `webos/` folder: `ares-package .` to build the `.ipk`, `ares-install <file>.ipk` to install it).
3. Same limit as Tizen: the actual packaging step needs the webOS CLI installed on a real PC,
   which this environment can't do (no network access to install it here). The `webos/` project
   folder is ready for that step.

## GitHub Pages (hosts the Hisense/VIDAA version)
A workflow (`.github/workflows/pages.yml` in the public repo) publishes `smarttv/core/` to the
`gh-pages` branch on every change. GitHub Pages itself still needs enabling once, by hand, since
that one setting isn't reachable through this environment's GitHub access:
1. Open `https://github.com/thescorpio007/nova-iptv-app/settings/pages` in Chrome.
2. Under "Build and deployment" → Source, choose "Deploy from a branch".
3. Branch: `gh-pages`, folder `/ (root)`, Save.
After that one-time step, the site stays live and updates itself automatically.

## Known limits (stage 1, flagged openly)
- No `hls.js` — relies on each TV browser's own native HLS (`<video>`) support. Expected fine
  on real Tizen/webOS/VIDAA hardware (all WebKit-based), but unverified — there's no real TV
  browser in this sandboxed build environment to test against.
- CORS: the channel-list API call goes straight from the TV browser to your Xtream server. If
  that server doesn't send CORS headers, the list won't load even though the server is fine —
  video playback itself isn't affected by this. If it turns out to be a real problem, a small
  proxy is the fix for a later stage.
