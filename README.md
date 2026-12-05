# DroidDeck 0.7.11 (On-Demand Steam Fork) APK

- Source branch: `on-demand-steam-0.7.11`
- Commit: `4c24d79`
- APK size: 174136386 bytes
- APK SHA-256: `13189914686dfce6d1a71606bac06b5b2ffd42fa5bd0b25f53acf0f80af68391`

## Changelog (since 0.7.11)
- On-demand Steam runtime download & removal
- On-demand Proton Experimental (ARM64) download & removal
- Fixed non-ASCII / Chinese path game launch (`LANG` locale propagation for glibc Proton)
- Direct `Lossless.dll` import for LSFG frame generation without requiring Steam login
- Removed floating `LOCAL | <sha>` build watermark on local builds
- Allow picking local games from DroidDeck's Linux system directory (`LinuxRuntime.rootDir`) in the Library add-game picker
- Eliminated FUSE `readlinkat`/`fstatat` amplification in `libddnatv-hook.so` and cached `droiddeck-game-env` directory scans
- Optional **Root direct storage (`/data/media/0`)** toggle in Settings → Performance to bypass Android MediaProvider FUSE
- Fixed root direct storage game launch, Wine `dosdevices` path resolution under identity `filesDir` & relative `openat`, Xwayland auth, root `droiddeck-agent` JSON permissions & guest env, and fast `su` teardown
- Fixed Proton upgrade prefix crash (`FileExistsError: [Errno 17]` in `pfx_copy`) by pruning dangling Proton symlinks in `pfx/drive_c` before launch
- Bounded launch-time WinComponents catalog network refresh so slow GitHub connections no longer stall "启动中…"

## Reassemble APK

### Linux / macOS / Termux
```bash
cat DroidDeck-0.7.11-on-demand-steam.apk.part* > DroidDeck-0.7.11-on-demand-steam.apk
sha256sum -c SHA256SUMS.txt
```

### Windows (PowerShell)
```powershell
cmd /c copy /b DroidDeck-0.7.11-on-demand-steam.apk.part00+DroidDeck-0.7.11-on-demand-steam.apk.part01+DroidDeck-0.7.11-on-demand-steam.apk.part02+DroidDeck-0.7.11-on-demand-steam.apk.part03 DroidDeck-0.7.11-on-demand-steam.apk
Get-FileHash DroidDeck-0.7.11-on-demand-steam.apk -Algorithm SHA256
```
