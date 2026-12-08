# DroidDeck 0.8.0 Test Build (`29d8233`)

- **Source branch**: `on-demand-steam-0.8.0` (`29d823348cd3114804be65d790c218e79750a19b`)
- **APK**: `DroidDeck-0.8.0-on-demand-steam.apk` (194204780 bytes)
- **SHA-256**: `a0c45241cb614cfa6855891037862f2b554d48ea8188744b135a7eec854807fb`
- **Signature**: AOSP testkey (v1 + v2 + v3, compatible with previous builds)

## Changes in this build
- Aligned to official **DroidDeck 0.8.0** (`f51233cd`), keeping `DroidDeck-Bionic` untouched
- Added opt-in **Multi-game shared Wine/Proton prefix** (`compatdata/4294967290`):
  - Global switch (OFF by default): **Settings → Performance → Compatibility → Share one Wine prefix across games**
  - Per-game override: **Game Settings → Shared prefix** (Follow global / Shared prefix / Dedicated prefix)
  - Supports both No-Steam and Steam client launches; protected from Storage Cleaner
- Preserves all fork features (on-demand Steam, removable Valve Proton ARM64, Linux rootfs local game picker, opt-in Root Direct Storage `/data/media/0`, hidden local watermark, bounded launch catalog fetch, Proton dangling symlink pruning)

## Merge & Verify

### Linux / macOS / Termux
```bash
cat DroidDeck-0.8.0-on-demand-steam.apk.part* > DroidDeck-0.8.0-on-demand-steam.apk
sha256sum -c SHA256SUMS.txt
```

### Windows (CMD)
```cmd
copy /b DroidDeck-0.8.0-on-demand-steam.apk.part00+DroidDeck-0.8.0-on-demand-steam.apk.part01+DroidDeck-0.8.0-on-demand-steam.apk.part02+DroidDeck-0.8.0-on-demand-steam.apk.part03+DroidDeck-0.8.0-on-demand-steam.apk.part04 DroidDeck-0.8.0-on-demand-steam.apk
certutil -hashfile DroidDeck-0.8.0-on-demand-steam.apk SHA256
```

### Windows (PowerShell)
```powershell
$out = [IO.File]::Create("DroidDeck-0.8.0-on-demand-steam.apk")
Get-ChildItem "DroidDeck-0.8.0-on-demand-steam.apk.part*" | Sort-Object Name | ForEach-Object {
  $b = [IO.File]::ReadAllBytes($_.FullName)
  $out.Write($b, 0, $b.Length)
}
$out.Close()
Get-FileHash "DroidDeck-0.8.0-on-demand-steam.apk" -Algorithm SHA256
```
