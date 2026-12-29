<h1 align="center"><img src="windows/winres/icon.png" width="96" alt=""><br>DirDuo for Android</h1>

<p align="center">A two-pane file manager: one pane your files come from, one they go to.<br>Pair your devices with a six-digit code and open each other's files, or mount a phone as a drive letter on Windows.<br><b>No accounts, no ads, nothing to unlock.</b></p>

<p align="center"><a href="https://github.com/darkuni/dirduo-android/releases"><b>Download</b></a></p>

<p align="center">
  <img src="docs/panes-dark.png" width="250" alt="Two panes: a trip's photos on the phone above, a paired tablet's Photos folder below">
  <img src="docs/pair-light.png" width="250" alt="Pairing: both devices show the same six-digit code">
  <img src="docs/picture-dark.png" width="250" alt="A picture open in the built-in viewer">
</p>

> **This is a beta.** It's new, so keep a backup of anything you can't replace.

## Pair two devices, no account

Open **Devices** on two Android devices on the same Wi-Fi, tap **Pair**, and check that both show the same six digits. From then on, each one shows up in the other's panes like a drive.

- Nothing goes through a server or leaves your network.
- Traffic is encrypted, and each device proves who it is with a key held in Android's key store.
- Paired devices get full access. You can switch any of them to read only, or unpair it, and that applies right away, even in the middle of a transfer.
- New devices can only ask to pair while the Devices screen is open.

## DirDuo Drive: your phone as a drive letter

<p align="center"><img src="docs/drive.png" width="820" alt="DirDuo Drive on Windows, with a tablet open in Explorer as drive M"></p>

A small Windows tray app that pairs the same way, then mounts the device in Explorer. Copy, save and edit as you would on any drive. It lets go when the device leaves and reconnects when it's back.

It needs Windows 10 or 11 (64-bit) and [WinFsp](https://github.com/winfsp/winfsp), a free driver it offers to install for you.

## What else is in it

**Opens**
- Internal storage, SD cards and USB drives
- SMB 2 and 3 shares, SFTP, FTP, FTP with TLS, WebDAV and DLNA media servers
- zip, 7z, tar and RAR (up to version 4) archives, in place, like folders
- The whole system on rooted devices

**Does**
- Copy, move, delete and rename in the background, with pause, stop and a choice for every name clash
- Batch rename with patterns, zip, share, favorites, search, and a view of what's using space
- View pictures, PDFs, SQLite databases and hex; view and edit text
- Play music and video with subtitles, straight from any place above
- SSH terminal
- Encrypted vault with password and fingerprint
- App manager: open, save the APK, uninstall
- Browser access: reach the device's files from a PC's browser with a PIN

**Keyboard:** Tab switches panes, F2 renames, F5 copies, F6 moves, F7 makes a folder, Delete deletes, Ctrl+F searches.

## Install

**Android 8.0 or later:** download `DirDuo-….apk` from [Releases](https://github.com/darkuni/dirduo-android/releases) and open it. Android asks you to allow installs from your browser the first time.

**Windows:** download `DirDuoDrive-….exe` and run it. There's no installer. It isn't code signed, so Windows may warn you: choose **More info**, then **Run anyway**. You can check the download against `SHA256SUMS.txt`.

**Updates:** both apps look at this page once a day and tell you when there's a new version. One click installs it, nothing installs without that click, and you can turn the looking off. On Android it's under **About DirDuo**. Versions before 0.1.0-beta.3 can't do this yet, so get that one by hand.

**Is it really ours?** From 0.1.0-beta.2 on, the APK is signed with one permanent key. DirDuo Drive checks its updates against the same key before it runs them. Its SHA-256 fingerprint:

```
00fcebd7a14252079133d7bc77cd158092b1cdb93620f73226d085d67ea94e6e
```

## Permissions, and why

| Permission | Used for |
| --- | --- |
| All files access | Showing and changing your files. The app can't work without it |
| Network and Wi-Fi | Pairing, servers and browser access. DirDuo has no analytics. The only thing it contacts by itself is GitHub, once a day, to look for a new version, and you can turn that off |
| Notifications, foreground service | Keeping transfers and sharing alive with the screen off |
| Install apps | Updating itself, when you say so |
| See and uninstall apps | The app manager |
| Fingerprint | Unlocking the vault |

## Good to know

- **Browser access, plain FTP and WebDAV without HTTPS aren't encrypted.** Use them on networks you trust. Pairing and DirDuo Drive always are.
- **A forgotten vault password can't be recovered.** By anyone.
- Not here yet: cloud drives, RAR5 archives, SMB 1.

## Build it yourself

The phone app needs JDK 17 and the Android SDK: `./gradlew assembleRelease`. DirDuo Drive is in [`windows`](windows) and needs Go: `CGO_ENABLED=0 go build -ldflags "-H windowsgui" -o DirDuoDrive.exe .`

Every change is built and unit tested, run against real SMB, SFTP, FTP, FTPS and WebDAV servers, driven through its screens on Android 11 and 14 emulators, and used through a mounted drive letter on Windows.

Found a bug? [Open an issue](https://github.com/darkuni/dirduo-android/issues) with your device, its Android version, and what you did.

## License

[MIT](LICENSE), from MonroeWorld LLC. The software DirDuo is made with is credited in [legal/licenses.txt](legal/licenses.txt) and [windows/licenses.txt](windows/licenses.txt).

DirDuo Drive uses [WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos](https://github.com/winfsp/winfsp).

Looking for the desktop version? [DirDuo for Linux and SteamOS](https://github.com/darkuni/dirduo).
