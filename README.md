# Fluid

OLED true-black WebGL fluid simulation. Open the GitHub Pages link in Chrome and choose "Install app" to add it to your home screen.

## Android app

`android/` holds a small Android app that wraps the same page and gives it Android's native haptics (Android 16 envelope effects, haptic primitives, real strength control). GitHub Actions builds it on every change; download `Fluid.apk` from the latest release:
https://github.com/wheelerfred813-alt/fluid/releases/latest/download/Fluid.apk

The signing key in `android/fluid.keystore` is a throwaway key kept in the repo so every build can update the installed app.
