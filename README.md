# MobileCode

[opencode](https://opencode.ai) as an Android app. It runs entirely on the phone and
keeps working when you leave the app, swipe it away or lock the screen. A session ends
when the AI ends it, when you stop it, or when Android kills the app.

## How it works

- The app is a small shell around the official opencode release. It is not a source fork,
  so updating means changing a version number.
- On first launch it downloads Alpine Linux and opencode (roughly 100 MB, checksums verified)
  into its private storage. [proot](https://github.com/termux/proot) runs them without root.
- A foreground service owns opencode, restarts it if it crashes, and holds a wake lock
  while a session is working.
- The screen is opencode's own web interface, served on localhost behind a random password.
- You get a notification when a session finishes, asks a question or needs permission.

## Install

Needs Android 8 or later on a 64-bit device. Build with `./gradlew assembleDebug`, or take
`MobileCode-apk` from the latest GitHub Actions run, and install the APK by hand.
Android may warn that it was built for an older version. This is deliberate: newer targets
may not run downloaded programs, which also rules out the Play Store.

On first launch, allow notifications and unrestricted battery use, then connect a
provider in opencode's settings.

## If Android still kills it

- **Samsung, Xiaomi, Huawei, OnePlus and others** add their own battery limits. Set the app
  to "Unrestricted" and see [dontkillmyapp.com](https://dontkillmyapp.com).
- **Android 12 and later** kills apps with many child processes. On Android 14+, turn on
  Developer options → "Disable child process restrictions".
- After a kill, Android normally restarts the service. Your sessions are saved, but the
  interrupted one needs a new message to continue.

## Files

Projects are in `/root/projects`, inside the app's private storage: **uninstalling deletes them**,
so push to git. `/shared` in the terminal is `Android/data/dev.mobilecode/files` on the phone.

## Updating opencode

Change `OPENCODE` and the two SHA-512 digests in `Linux.kt`. Projects are kept.

## Third-party binaries

`app/src/main/jniLibs` holds unmodified builds from the Termux repository: proot 5.1.107.105
(GPL-2.0), libtalloc 2.6.0 (LGPL-3.0) and libandroid-shmem 0.7 (BSD-3-Clause). Sources:
[termux-packages](https://github.com/termux/termux-packages).
