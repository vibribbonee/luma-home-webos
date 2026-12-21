<img src="app/src/main/res/mipmap-xhdpi/ic_launcher.png" alt="" width="64" height="64" align="right">

# LumaX

A calm home screen for Google TV and Android TV, made for the remote.

![LumaX: the clock and a dock of apps](../docs/lumax.jpg)

LumaX works on its own. It gets better together with:

- **Luma Home on an LG TV:** both share one Home button, one set of settings, and their apps and inputs. No Home Assistant needed.
- **Home Assistant:** room controls, cameras and Assist.
- **A Samsung soundbar:** its HDMI inputs become tiles.

## Install

1. Install the APK from the newest [LumaX release](https://github.com/vibribbonee/luma-home-webos/releases?q=lumax).
2. Open LumaX and go to **Settings → LumaX settings → Setup**. It lists what's left to do.

Updates show up under **Settings → LumaX settings → System → Software update**.

## Use it

- **Hold OK on a tile** to move or hide it, or give it another picture.
- **Hold Home** for room controls over whatever you're watching.
- **Hold the mic button** to talk to Assist.

## Connect more

All under **Settings → LumaX settings**:

| | |
|---|---|
| **LG TV** | Finds the TV. Accept the question on the TV's screen. |
| **Home Assistant** | Finds it on your network. Paste an access token. |
| **Soundbar** | Turn on IP control in the SmartThings app first. |

## Something off?

- **The Streamer goes to sleep when you switch input:** check its HDMI-CEC settings.
- **LumaX can't find your TV:** both need to be on the same network, with the TV on.

## Remove it

Pick your old home and assistant again under **Remote and assistant**, then uninstall LumaX.

## Build

```bash
./gradlew testReleaseUnitTest lintRelease assembleRelease
```

Needs JDK 17+ and the Android SDK. Without a signing key you get a debug-signed APK, which can't update an installed release. To sign, set `LUMAX_RELEASE_STORE_FILE`, `LUMAX_RELEASE_STORE_PASSWORD`, `LUMAX_RELEASE_KEY_ALIAS` and `LUMAX_RELEASE_KEY_PASSWORD` in `~/.gradle/gradle.properties`.

[How the TV link works](../docs/direct-link.md)

Based on CleanYourTV ([MIT](LICENSE)). Steam mark from [Simple Icons](https://github.com/simple-icons/simple-icons/blob/develop/icons/steam.svg). The [Switch 2 mark](https://commons.wikimedia.org/wiki/File:Nintendo_Switch_2_logo_transparent_without_text.svg) is Nintendo's.
