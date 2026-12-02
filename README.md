# ArmPlay

A console-style launcher for Android. Every ROM shows up under its own name, and when you start one ArmPlay opens it **in the real emulator app**, like Dolphin, Azahar, Eden or Vita3K. Your saves, DLC, updates and per-game settings all stay in the emulator where they already are. Android games and Steam games (through GameNative or DroidDeck) appear in the same library.

## Build and install (Android Studio)

1. Clone this repository (or download it as a ZIP), then in Android Studio choose **File > Open** and pick the folder. Let it sync; it downloads Gradle the first time.
2. Plug in your phone with USB debugging on, choose it at the top, and press **Run ▶**.
   For the lightest build, use **Build > Generate Signed App Bundle / APK > APK > release**. It's shrunk and still installs straight away.

It's plain Android apart from two libraries used only by the optional wireless-debugging helper ([LibADB Android](https://github.com/MuntashirAkon/libadb-android) and [Conscrypt](https://github.com/google/conscrypt)), so the APK stays small. While a game is running, ArmPlay frees its pictures and sits idle.

Requires Android 11 or newer. Tested mainly on a Xiaomi phone held sideways with a Bluetooth controller.

## Phone setup (one time)

1. **Allow all files access.** ArmPlay asks for this on first start so it can read `/storage/emulated/0/ROMs`. It never changes your files.
2. **Give each emulator your ROMs folder.** Dolphin, Azahar, Cemu, PPSSPP, Eden and the others are handed the game file directly, and Android only lets them open it if that emulator was given the folder. In each emulator, add `ROMs` (or the console's subfolder) as a game folder. Most of them already have it if you've been using them.
3. **Controller Home button.** In ArmPlay, open Settings (gear, or Start) and choose **Controller Home button opens ArmPlay**. In Accessibility, turn on **ArmPlay Home button**. Pressing the Home/Guide button now brings ArmPlay up from anywhere, even inside a game. It only listens for that one button.
4. *(Optional)* **Use ArmPlay as the Home screen** under Settings, so the phone's own Home goes there too.
5. *(Optional)* **Box art key.** Covers come for free from the libretro thumbnail sets, matched by file name, and from Steam. For better covers on everything, including Switch, Wii U and Android games, add a free SteamGridDB API key (steamgriddb.com > Preferences > API).

## Folders it reads

Inside your ROMs folder, each console subfolder is matched by name, in any case:
`GameCube` · `Wii` · `Wii U` · `Switch` · `3ds` · `ds` · `Game Boy` · `Game Boy Color` · `Game Boy Advance` · `NES` · `SNES` · `N64` · `PS1` · `PS2` · `PSP` · `PS Vita` · `PS3`

- **PS1** multi-disc games are grouped through their `.m3u`.
- **Switch** update and DLC `.nsp` files are skipped, so each game appears once.
- **Wii U** games can be a `.wua`/`.wud` file or a folder with `code/*.rpx`.
- **PS Vita** and **PS3** use the real title from `PARAM.SFO`. Vita3K starts the game by its title ID, so the game must already be installed in Vita3K.

## Which app opens what

| Console | Opens in (first one installed wins; change per game under Options) |
|---|---|
| GameCube / Wii | Dolphin |
| Wii U | Cemu |
| Switch | Eden, suyu, Citron |
| 3DS | Azahar, Citra |
| PSP | PPSSPP |
| PS Vita | Vita3K |
| PS3 | aPS3e, ARMSX3 (RPCSX only opens to its own list) |
| PS2 | NetherSX2, ARMSX2 |
| DS | melonDS, DraStic, RetroArch |
| PS1 | DuckStation, RetroArch |
| GB / GBC / GBA / NES / SNES / N64 | RetroArch |
| Steam | GameNative, DroidDeck |

**Lemuroid** and **RPCSX** don't let other apps choose which game to start, so ArmPlay can only open them to their own game list. For your Game Boy, GBA, GBC, NES and DS games to open directly, install RetroArch (Play Store, 64-bit) with the matching cores (mGBA, Gambatte, FCEUmm), or melonDS for DS and DuckStation for PS1. **Settings > Emulators** shows what each console will use.

**Steam games:** Settings > **Add a Steam game**, then search for it by name. It opens in GameNative by its Steam ID; the game must be installed in GameNative.

## Controls

| | Controller | Touch |
|---|---|---|
| Move | D-pad / left stick | Swipe |
| Play | A | Tap a game, then tap it again (or **Play**) |
| Back | B | Back gesture / tap outside a menu |
| Game options | X | Long-press a game, or **Options** |
| Switch Home / Library | LB / RB | Tap the tabs |
| Library filter / sort | Y / Select | Tap **Filter** / **Sort** |
| Settings | Start | Gear icon |
| Back to ArmPlay | Home / Guide button | – |

Button hints appear at the bottom when you use a controller and hide when you touch the screen.

## Achievements (RetroAchievements)

Settings > **Achievements**: enter your RetroAchievements username and your **Web API key**
(retroachievements.org > Settings > Keys), then **Check sign-in**. A game's Options then shows
**Achievements** with your progress, and the full list with badges and unlock dates.

Achievements are earned in the emulators themselves, so sign in to RetroAchievements inside each one too
(RetroArch, DuckStation, PPSSPP, Dolphin, melonDS...). Cartridge games (NES, SNES, N64, Game Boy, GBA)
are matched exactly by their file; other consoles by name.

## Your own pictures

Options > **Cover from your photos** / **Background from your photos**: pick any picture, then drag and
pinch (or left stick and LB/RB) to place it in the card's exact shape. **Fit whole picture** shows all of
it on a blur of its own colours instead of cropping.

## Status corner

Next to the clock: the controller's battery (red under 20%), mobile signal with 5G / 4G, Wi-Fi and the
phone's battery. ArmPlay asks once for "phone" permission: it's only used to tell 5G from 4G.

## 1.6
- Game page: X / long-press opens a full page for the game (cover and stats on the left, tiles for Play, Pictures,
  Manage, Recent sessions and Info).
- Sessions: each play session saves its length, battery used, the phone's peak temperature (while the Home button
  helper is on), achievements unlocked and the device. Exact time per emulator with Settings > Library >
  Play time from Android (Usage access), which also fills in Android games' play time and last played.
- "Playing" tag: the game you started stays marked (and first on Home) while it's open behind ArmPlay; only one at a time.
- Achievement pop-ups: a banner over the game when you unlock a RetroAchievement (needs the Home button helper).
- Library: no header or key; Sort and the filter (with the game count) float bottom right. Even spacing, centred grid.
  "Newest system" sort puts the newest consoles first.
- Crop editor: zoom out to the whole picture, the stick looks around, and Adjust reopens the original picture.
- Renaming no longer resets a game's pictures. Backgrounds load right away after a fast scroll.

## 1.7
- Trophy Room (last tile on Home): your numbers, recaps, most and recently played, recently beaten and recent
  RetroAchievements. Recaps (this and last quarter, this and last year, all time) play like a story.
- Loading screen: with the Home button helper on, ArmPlay's "Starting…" screen stays over the emulator until the game's
  window is up and settled (at most 15 seconds).
- Screenshots: Select + R1 while playing. Saved to Pictures/ArmPlay/<game>; browse them from the game's page.
  (After updating, switch the ArmPlay Home button off and on once in Accessibility so it may take screenshots.)
- Second screen (Settings > Screens): with a TV, monitor or a handheld's second screen, games open there and it shows
  the game you're on, big. "Move ArmPlay to the other screen" puts ArmPlay on the small screen of dual-screen handhelds.
- Fixes: "Play time from Android" only says On when it really is; the logo moved back a little from the edge.

## 1.8
- Wireless debugging helper (Settings > Phone), built in like Shizuku: pair once (the code goes into ArmPlay's
  notification). After that ArmPlay connects by itself on Wi-Fi, switches Wireless debugging back on after a restart,
  keeps the Home button helper switched on, and opens ArmPlay from games even when the phone blocks it.
  Uses LibADB Android and Conscrypt, bundled in the app. Off on mobile data.
- Quick menu: hold Home in a game. Time, battery, temperature, the game and session time; brightness, volume,
  do not disturb, airplane mode, performance display, screenshot, back to ArmPlay, close game.
- Performance display: Select + Y. FPS and CPU temperature (with the helper), battery and its temperature.
  Sessions now save the average FPS too.
- Home touch scrolling: a flick picks the game it will land on and glides there (no overshoot and spring back), ticks
  for every game passed, and any sideways drag moves the games.
- Where you play (optional, Settings > Achievements): each session notes the rough area (about 1 km, kept on the phone);
  recaps get a "Where you play" page with your top places and a little map. "Forget my places" removes them all.

## Privacy

Everything ArmPlay keeps (play time, sessions, screenshots, your RetroAchievements sign-in, optional "Where you play" areas) stays on your phone. It talks to the internet only for box art (libretro thumbnails, Steam's CDN, SteamGridDB if you add a key) and RetroAchievements if you sign in.

## Support

If you like ArmPlay, you can support its development on [Ko-fi](https://ko-fi.com/holmwy). It is optional; the app never asks, and the link only sits in Settings.

## Not affiliated

ArmPlay isn't affiliated with or endorsed by any console maker, emulator, Steam/Valve, DroidDeck, GameNative or RetroAchievements. It doesn't include any games, BIOS files or emulators; it opens the ones you already have.

## License

Copyright (C) 2026 [holmwy123](https://github.com/holmwy123), the original creator of ArmPlay.

GPL-3.0: you can use, change and share it; anything you share that is built on it must also be open source under the GPL. See [LICENSE](LICENSE).

**Credit required:** if you share ArmPlay or a version built from it (a fork, a repo, a release), you must credit holmwy123 as the original creator, with a link to this repository, in your README or project page (and in the app's about/credits screen if it has one). This is an additional term under GPL-3.0 section 7(b); see [NOTICE](NOTICE).

Third-party code keeps its own license: LibADB Android (GPL-3.0-or-later / Apache-2.0) and Conscrypt (Apache-2.0).
