# DirDuo for Android

A two-pane file manager: one pane your files come from, one they go to. Everything is included, with no ads, no accounts and nothing to unlock.

## Pair two devices, no account

Open **Devices** on two Android devices on the same Wi-Fi, tap **Pair**, and check that both show the same six digits. From then on each one appears in the other's panes like a drive.

- Nothing goes through a server or leaves your network
- Traffic is encrypted, and each device proves who it is with a key kept in Android's key store
- Paired devices get full access; switch any of them to read only, or unpair it, and that applies right away, even in the middle of a transfer
- New devices can only ask to pair while the Devices screen is open

## What it opens

- Internal storage, SD cards and USB drives
- SMB 2/3 shares, SFTP, FTP, FTP with TLS, WebDAV and DLNA media servers
- zip, 7z, RAR (up to version 4) and tar archives, in place, like folders
- The whole system on rooted devices

## What it does

- Copy, move, delete and rename in the background, with pause, stop and a choice for every clash
- Batch rename with patterns, compress to zip, share, favorites, search, and a view of what's using space
- Viewers for pictures, text (with editing), hex, PDF and SQLite databases
- Music and video player with subtitles, streaming from any place above
- SSH terminal
- Encrypted vault with password and fingerprint
- App manager: open, save the APK, uninstall
- Browser access: open the device's files from a PC with a PIN

## Keys

Tab switches panes. F2 rename, F5 copy, F6 move, F7 new folder, Delete, Ctrl+F search.

## Building

`./gradlew assembleDebug`. Needs JDK 17 and the Android SDK. Android 8.0 or later. Every push is built, unit tested, run against real SMB, SFTP, FTP, FTPS and WebDAV servers, and driven through its screens on Android 11 and 14 emulators.
