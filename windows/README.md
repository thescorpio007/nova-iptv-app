# Nova IPTV for Windows (32-bit)

The Windows version of Nova IPTV. It runs on every PC from **Windows 7 SP1 to Windows 11**,
32-bit or 64-bit, and plays everything through the VLC engine.

## Download

GitHub builds it automatically whenever something in `windows/` changes.
Open the repository's **Releases** page and take the newest **"Nova IPTV for Windows"** release:

- **NovaIPTV-Windows-4.0-build-N-Setup.exe** — installer with Start-menu and desktop shortcuts,
  and (optional) "Open with Nova" in the right-click menu of video files. Your default player stays.
  On old PCs without .NET Framework 4.8 it installs it first (needs internet).
- **NovaIPTV-Windows-4.0-build-N-Portable.zip** — unzip anywhere (even a USB stick) and run `Nova.exe`.
  Settings stay in the `data` folder next to it.

Every build has its own number: the version shows as **4.0 (build N)** in Settings › About and on the welcome screen.

## Phase 1 features

- Several Xtream accounts shown together in Live TV / Films / Series, each account in its own section
- Paste a full M3U / Xtream link and the account fields fill in
- Live TV: groups, channels with logos, preview box, programme guide (now / next / later)
- Films & series: poster grid, information pages (plot, cast, director, rating, trailer), seasons and episodes
- Player (VLC): full screen, ▲▼ channel change, automatic reconnection, audio / subtitle / picture choice,
  next episode plays by itself
- ★ Favorites in every zone, search across all accounts
- Keyboard and air-mouse friendly; "Designed by A.Hamrouni" on every page

## Disk buffer, watchdog, recording, downloads

- **Disk buffer** (on by default): every live channel, film and episode is downloaded to
  `Downloads\NovaIPTV\Buffer` first and played from there. Folder and sizes are in Settings
  (live 600 MB ≈ 15 min HD, films 2 GB; oldest removed first). Live TV can be paused,
  rewound 30 s at a time (←) and brought back to live (L).
- **Watchdog**: a stream that stops, freezes or is refused is reconnected after 1 s, 2 s, 4 s … up to
  every 30 s, for as long as you watch. A channel that never sends video is skipped to the next one
  (on by default, Settings).
- **Recording**: R on a channel (list or player) saves it as .ts in `Downloads\NovaIPTV\Recordings\<channel>`,
  using the same connection as watching. It continues after the player closes until you stop it.
- **Downloads**: ⬇ Download / ⬇▶ Download & Watch on film pages, episode / season downloads on series
  pages, D in the player. Saved in `Downloads\NovaIPTV\Films` and `Series\<show>\Season N`, one at a time,
  resumed after drops and restarts. MKV / MP4 files whose index is at the end start normally: the single
  download jumps to the end, then comes back.
- **One-connection accounts**: a download waits while you watch on that account; watching another channel
  while recording asks first.

## Options from the Android app (2.0)

- **Open link** tab: play / Download & Watch / download any http(s), M3U or HLS link; recent links with date
  and time (Delete / Delete all); Advanced Referer and User-Agent per site; automatic browser retry on 401/403;
  drag & drop a file or link onto Nova; "Open with Nova" from the right-click menu.
- **Downloads**: 1 / 2 / 4 / 8 / 16 connections and a speed limit, separately for your IPTV servers and for
  other links — never more than the server allows, one connection always kept free for watching; HLS downloads.
- **External players** (VLC, MPC-HC, MPC-BE, PotPlayer, Kodi, mpv…) chosen per kind: live, films, series,
  catch-up, files & links, plus a fallback when the built-in player can't play something.
- **Backup & restore** with the same `.bak` file as the Android box (optional password), saved in
  `Downloads\NovaIPTV\Backups`; restore from a file or a OneDrive / Google Drive / Dropbox link.
- **Accounts link**: one accounts file on the web, read every day; Save accounts list.
- **Audio, subtitles & stream info** panel (T), load .srt / .vtt / .ass files, subtitle size / colour / box.
- **Edit mode** (Ctrl+E) to hide and reorder groups, channels and posters; Enter twice on a poster asks to hide it
  (No first); **parental PIN** (5-minute unlock, Lock now) and a hidden-items list in Settings.
- **Sorting** per zone (Ctrl+S), Recently watched tab, resume where you stopped.
- **Catch-up** (C) for channels with an archive, groups / channels list and recent-channels bar over the video,
  watchdog "jump to live" or "full repair" (other account).
- **Search** filters: All / Channels / Films / Series, all servers or one (remembered).
- **Display**: clock position, posters per row, row height, programme on air under each channel,
  list transparency; play the last channel at start-up.
- **Remote control**: every button can be changed (Settings › Remote control & keyboard).
- **VPN**: "only play when a VPN is connected".

## October 2026 upgrades from the Android app

- **Parental filters**: age filter with the USA ratings (OFF · G · PG · PG-13 · R · NC-17, by genre & name rules or the TMDB film
  database), word filter (5 word groups + your own words), adult channels and groups hidden, exceptions ("allow anyway").
  Settings and PIN are kept in `Downloads\NovaIPTV\Filter` (back after a reinstall), with `hidden-list.txt`.
- **Status dots** on channels, film posters and episodes: green works · red not working · orange format problem · grey not checked.
- **≈ Similar channels**: the same channel in other groups of the server (lighter versions first) or on your other server —
  offered by itself when the line is too slow.
- **Live buffer by time** (5 / 10 / 15 min), fast start with a 15 s cushion that grows to 2 min while you watch, channels that
  don't work skipped after 8 s (more for servers that are learned to start slowly).
- **Open in another player** when Nova can't play something (10 s countdown, a key stops it); every choice popup counts down.
- **Player**: 🔊 volume boost 100–200 % (this video / always for this channel or film / everything) with a soft limiter,
  ☀ brightness, quality badge (4K · FHD · HD · SD, HEVC, 50 fps), Back twice to stop a film, ↗ "Play with…" list in your order.
- **Downloads**: one at a time per IPTV server + 4 links at once, in two sections, with what each one waits for and the time
  left; "Watch now" can start inside any part already saved; HLS films read ahead on disk in pieces (1 GB by default).
- **Backups**: everything / IPTV only, and "my lists only" (`_list.bakL`); the box's browser part is kept for the way back.
- **Search index** export / import (`.novaindex`, same as the box) in `Downloads\NovaIPTV\Index`, picked up by a new install.
- **Last problem**: playback report (today / 3 / 7 days, no logins) and why Nova closed, in `Downloads\NovaIPTV\Logs`.
- **Settings in 7 groups** like the box (two columns on a wide window), and **Reset all settings to Nova defaults**.
- Double click on a group or channel asks "Hide …?" (No first, No by itself after 10 s). The 🆕 Recently added group was removed.

## December 2026 upgrades from the Android app (4.0)

- **No repeated second on live reconnect**: when the provider cuts the line and Nova joins again, the new data is compared with the video
  already saved and the repeated part is left out (exact, byte for byte). Reconnects that don't overlap are stored as they come.
  Every reconnect is listed in the playback report (**LIVE RECONNECTS**): how long the line lasted, the gap, and what was left out.
- **7-day record**: a text file a day in `Downloads\NovaIPTV\Logs\Live` (`nova-2026-12-02.log`), updated every second, kept 7 days —
  what played, problems, reconnects, external players, recordings, and Nova's detailed lines. Copy it any time (Explorer or the network).
- **External players get live TV through Nova**: VLC, MPC-HC, PotPlayer… receive the channel from Nova's own address (one provider
  connection, the same buffer as Nova's player), not the provider's link. Nova frees the channel 20 s after the player closes;
  start, connection and close are in the report and the record.
- **Recording**: while you watch, ● Record starts a few seconds before the picture on screen (the video already saved is copied first);
  one recording file is limited to 4 GB (`RecordFileMb` in settings), then it continues in "part 2", "part 3"…
- **Updates**: checked every hour, test builds (GitHub pre-releases) included — Settings › About has the switch. New builds are verified
  (signed checksums, SHA-256) and offered at once.
- Version name is now **4.0 (build N)**, like the Android app.

## Keys

| Where | Keys |
|---|---|
| Everywhere | Arrows move · Enter opens / plays · Esc or Backspace = Back · F = favorite · F5 = reload · Ctrl+1…8 = tabs · Ctrl+F = search · Ctrl+E edit · Ctrl+S sort |
| Live TV | Enter = preview, Enter again = full screen · R = record · ← back to the groups |
| Player, live | ▲▼ channel · ←→ 30 s back / forward · L = live · Space pause · R record |
| Player, films | ←→ 10 s (Ctrl = 1 min) · Space pause · D download · PgUp/PgDn episode |
| Player | A audio · S subtitles · T audio/subtitles/info panel · Z picture · E external player · F full screen · M mute · + − volume |
| Series page | Enter play · W download & watch · D download episode · ←→ season |

## Project layout

- `Nova.Core` — Xtream API, models, storage (no user interface)
- `Nova.Core.Tests` — tests for the core, run by every build
- `Nova.App` — the WPF app (`Nova.exe`), .NET Framework 4.8, x86
- `installer.iss` — Inno Setup script for the installer

To build on a PC: open `NovaIPTV.sln` in Visual Studio 2022 and build **Release**.
