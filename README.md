# MakerPlay

> [!NOTE]
> Early-access Android runtime for locally running RPG Maker MV and MZ games

## Features

- Play RPG Maker MV and MZ games locally on Android
- Automatic decryption of game images and audio: MV (`.rpgmvp`, `.rpgmvo`, `.rpgmvm`) and MZ (`.png_`, `.ogg_`, `.m4a_`)
- Built-in support for LZ-String Base64 and Pako/zlib encoded game data
- Multithreaded file loading for smoother gameplay and faster access to game assets
- Automatic compatibility fixes for older games, plugins, missing optional files, fonts, and desktop-only features
- Steam and Greenworks compatibility for games that expect desktop services
- Per-game sandbox with isolated saves, writable files, settings, and web data
- Safe folder import with the option to copy a game into private storage or run it directly from its original folder
- Experimental WOLF RPG support: WOLF 3.31 `.wolf` archives are decrypted and unpacked during import, including Huffman/LZ compression; other newer and Pro archive encryption modes are not yet supported. For direct play, decrypted files and loose game files are placed in `MakerPlay-decrypted` inside the selected folder; original archives are preserved. An existing output directory must be moved or removed before importing again, and removing the game from the library leaves that directory untouched.
- On-screen controls with customizable layouts, plus keyboard and physical gamepad support
- Optional physical gamepad mapping in app and per-game settings; disable it for games with native controller support without affecting touch controls or keyboards (applies on next launch)
- Per-game display, performance, compatibility, and runtime settings
- Per-game RPG Maker plugin management in game settings for standard MV/MZ plugin manifests; same-name entries share a switch, game files are unchanged, and changes apply on the next launch
- English, Russian, and Simplified Chinese UI, selected automatically from the Android system language

## Build

First, fetch the SDL3 submodule (pinned to `release-3.4.14`) used by the
native WOLF RPG runtime:

```bash
git submodule update --init --recursive
```

Windows:

```powershell
.\gradlew.bat :app:assembleDebug
```

Linux:

```bash
./gradlew :app:assembleDebug
```