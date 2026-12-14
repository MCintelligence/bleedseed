# BleedSeed

Private Android vault (photos, videos, notes) with Seedling's photo editor built in. App id `com.sloplvi.bleedseed2`,
current version 3.9. The companion **BleedSeed Rescue** app is in [`rescue/`](rescue/).

## 3.9: encrypted sticker shelf
- The editor's shelf (stickers and saved creations) now lives in the vault, encrypted like photos (`Shelf.kt`):
  `<vault>/shelf/<id>.png`, a preview, and an encrypted index. The real vault and the decoy each have their own.
- On first start the editor moves any items from its old browser storage into the vault and deletes them there.
- Images are fetched from the app only when shown or used (`/vault/shelf/…`), decrypted in memory, never cached.

## 3.8: second review round
- **Wrong-code lockout** shared by the keypad and the dialer code and kept on disk (`Lockout.kt`, unit-tested):
  5 wrong codes lock entry for 30 s, doubling up to 8 min. Survives closing the app and clock changes. The dialer
  code obeys it too, because any app can send BleedSeed fake dialer-code messages.
- Codes are checked off the main thread; the keypad ignores taps while checking and forgets digits when hidden.
- The vault no longer stays open forever if you leave a picker or share sheet for another app: it locks after
  5 minutes, and always when the screen turns off.
- Sharing: read-only, errors reach the other app instead of a silently short file, no plaintext temp file on
  Android 10, files over 256 MB are streamed.
- Notes: links limited to web, mail and phone; unreadable notes say so; autosave no longer re-decrypts the note.
- Keyboards are asked not to learn anything typed in BleedSeed.
- `tools/build_editor.py` leaves out the non-SIMD runtime, threaded builds and source maps.

## 3.7: security review fixes
- **New media is encrypted with chunked AES-256-GCM** (`ChunkedGcm.kt`): still seekable, and now any change,
  reordering or truncation of a file is detected. Media saved before 3.7 (AES-CTR) still opens; it is not rewritten.
  Tested on the JVM in `ChunkedGcmTest` (every size around chunk edges, random seeks, bit flips, cut-offs, swaps).
- **Vault codes are no longer stored as typed**: salted PBKDF2-HMAC-SHA256 hashes. Older plain-text codes are
  hashed and deleted automatically. Settings can change a code but no longer show it.
- **Notes can't be wiped by a failed decrypt**: an unreadable note opens read-only instead of as an empty note.
- Fixed: deleting an album could overwrite or lose items whose names clashed in Unsorted; an interrupted import
  could leave a half-written item; the vault key file wasn't synced before use.
- The unwrapped data key is dropped from memory when the vault locks. Erasing the decoy also clears its editor storage.
- Editor WebView: no content:// access, no web cache, haptics capped. The non-SIMD AI runtime (9 MB) was removed.

## 3.3 – 3.6: editor brush
- The brush shows the other layers in place while painting (layers on top see-through); the eye button shows the layer alone.
- **Erase / Restore** is one button (tap again to flip). Restore paints the layer back to how it looks without brush strokes.
- The lens sits under the finger, about twice its size, and its zoom follows the brush size.
- The live stroke uses the same drawing as the finished one, with a plain-edge fallback.
- The bottom layer starts locked, like Photoshop's Background.

## 3.2: the dialer code works again
Android 17 QPR2 still delivers `*#*#code#*#*` to BleedSeed but blocks apps from opening themselves in the
background. The fix is one permission, "Display over other apps" (`Overlay.kt`, Settings → Dialer code).
3.1's call-redirection "Dial to open" was removed. 
3.0.1 fixed the BleedSeed settings section showing twice.

> **KEEP THE SIGNING KEY SAFE.** It is not in this repository. To build, put `bleedseed.jks` in `keystore/`
> and create `keystore/keystore.properties` with `storePassword=…`, `keyAlias=bleedseed`, `keyPassword=…`.
> Both files are git-ignored. Without them the build is signed with a throwaway key and won't install over BleedSeed.
> Android only installs a BleedSeed update over your current one if it's signed with this exact file.
> Lose it and the next version can only be installed by uninstalling, which deletes the vault.
> Keep a copy outside your phone (cloud drive, USB stick, email to yourself).

## What changed in 3.0
- **New app id `com.sloplvi.bleedseed2`**: installs next to 2.0, whose signing key was lost.
- **Lock screen**: the app icon opens a keypad. Your code opens the vault; the decoy code opens the decoy.
  First launch asks you to choose a code. This works on every Android version.
- **Dialer code** (`*#*#code#*#*`) still works where the phone allows it. Android 17 stopped delivering it to 2.0.
- **Hiding the icon** is only allowed after the dialer code has actually opened BleedSeed on this phone.
- **Media → ⋮ → Import a folder**: imports a whole folder; subfolders become albums, notes and files go to Story.
- The installed build stays debuggable on purpose, so BleedSeed Rescue can bring the icon back if needed.
  **Known weakness:** with USB debugging on and the phone unlocked, a computer can read the app's files and memory.

# BleedSeed

A hidden Android vault by **SlopLVI**. Open it from its icon (a keypad) or by dialing `*#*#code#*#*`. Photos, videos and Obsidian-style notes, plus a built-in photo editor and sticker maker.

- **One permission:** "Display over other apps", only so the dialer code can open BleedSeed on Android 17 QPR2+.
  No internet, no storage, no camera, microphone or location.
- **Decoy vault.** A second code opens a separate vault with its own photos, videos, notes, albums and settings. Once a decoy exists, the launcher's setup screen behaves as the decoy.
- **Gallery modelled on Fossify Gallery** (written from scratch, no Fossify code): albums hold photos and videos together and show as cover tiles or a list, with sort, filter (images / videos / GIFs), search, pinning, custom covers and a "show all media" view. Inside an album: grid or list, group by day / month / type / extension, drag to select, move, copy, rename, **batch rename** (add to start or end, or name + number), favourites, rotate, export, properties with EXIF, and a 30-day recycle bin. Special albums: Unsorted, Public, Favourites, Recycle bin.
- **Viewer**: photos and videos in one swipeable pager, deep zoom (only the visible part decoded at full detail), animated GIFs, swipe down to close, slideshow; videos get their own controls, double-tap to skip, brightness and volume swipes, playback speed and loop.
- **Files in Notes.** Import any file; PDFs open in a built-in viewer (decrypted only in memory), text files in a text viewer, others in another app on request. Link them from notes with `[[file/name.pdf]]`.
- **Everything is encrypted at rest** — see Encryption below.
- The app is labelled **BleedSeed** everywhere, including the phone's app list and Settings.
- Screenshots and the Recents preview are blocked. The vault locks as soon as you leave it.
- Files live in the app's private storage. App backups are off.
- App id `com.sloplvi.bleedseed2` (2.0 was `com.sloplvi.bleedseed`), Android 10+ (minSdk 29), targets Android 16.

## Encryption

Photos, videos and notes are encrypted on disk. Envelope scheme:

- A 256-bit AES key in the **Android Keystore** (hardware-backed where available, non-exportable) wraps a random data key. The wrapped data key lives in `vault/.dek`.
- **Media** (photos, videos): chunked AES-256-GCM in 64 KB chunks (from 3.7; seekable and tamper-evident). Media from
  before 3.7 uses AES-CTR and is still read. **Notes**: AES-GCM (authenticated). Vault codes: PBKDF2 hashes only.
- The data key is protected by the Keystore alone, not by your code: anything running as BleedSeed can unwrap it.
- Nothing is ever decrypted to disk. Thumbnails are decoded in memory; video plays through a decrypting `MediaDataSource`; Share and the editor's picker stream decrypted bytes through an in-memory pipe (`VaultContentProvider`); Export writes plaintext only to the destination the user chose.
- Files from an older build (no header) are read as plaintext and re-encrypted on next launch (`Crypto.migrate`).

See `Crypto.kt`.

## Photo editor

The editor is the Seedling web app, bundled into the vault and restyled:

- red accent and warm neutrals, light and dark
- no splash screen and no Seedling name
- only the light **Fast** AI model (U²-Net-p, 4.6 MB)

It opens from **Photos → wand icon**, or from any photo with **Edit** or **Make sticker**. Edited photos are saved (encrypted) into the vault's Photos, never the phone's gallery. **Stickers stay in the editor's own shelf** — usable while editing, but not shown in the photo vault.
From 3.9 the shelf is stored in the vault, encrypted (see 3.9 above). It runs in a WebView that can only load files from inside the app.

To pull in a newer Seedling, run this, then rebuild:

```
python3 tools/build_editor.py /path/to/seedling
```

## Notes

Notes are plain `.md` files. The editor has one button, **Attach**. Everything else is typed as markdown and styled as you type:

- `# headings`, `**bold**`, `*italic*`, `~~strike~~`, `==highlight==`, `` `code` ``, `> quotes`
- `- lists`, `1. lists` and `- [ ] tasks` carry on when you press Enter. Enter on an empty item ends the list.
- `[[Note name]]` links: typing `[[` closes the brackets and suggests matching notes. Renaming a note updates its links.
- `#tags`
- `![[photo/…]]` and `![[video/…]]` embeds, added with Attach

## Build

```
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # renders every screen to app/build/screens (light + dark)
```

A Play Store release needs a release-signed build (`assembleRelease` with your keystore).
