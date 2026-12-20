<img src="custom_components/luma_home/brand/icon.png" alt="" width="64" height="64" align="right">

# Luma Home

A home screen for rooted LG webOS TVs: your apps and HDMI inputs in one dock, with room controls from Home Assistant.

[![Add to Home Assistant Marketplace](https://my.home-assistant.io/badges/marketplace_repository.svg)](https://my.home-assistant.io/redirect/marketplace_repository/?owner=vibribbonee&repository=luma-home-webos&category=integration)

![Luma Home: the clock, room readings and a dock with two HDMI inputs and two apps](docs/home.jpg)

## Features

- **One dock** for apps and HDMI inputs, made for the remote. Pin, hide and rename tiles.
- **Room controls** over whatever you watch: lights with brightness and warmth, scenes, covers and switches.
- **Voice** with Home Assistant Assist from the TV remote.
- **Overlays** for doorbell cameras, notifications and announcements.
- **LumaX** on a Google TV Streamer links straight to the TV, with or without Home Assistant.

Luma Home works on its own. Home Assistant adds room controls, voice and overlays.

![Room controls next to the dock: two dimmable lights, a scene, curtains and an LED strip](docs/room-controls.jpg)

## Install

1. In **Homebrew Channel → Settings → Add repository**, add the [catalog](https://raw.githubusercontent.com/vibribbonee/webos-homebrew-catalog/main/repo.json). Install **Luma Home** and **Luma Camera Overlay**. Or get both IPKs from [Releases](https://github.com/vibribbonee/luma-home-webos/releases/latest).
2. Open Luma Home. **Settings → Setup** lists what's left.

### With Home Assistant

1. Add the TV with Home Assistant's **LG webOS TV** integration.
2. Install Luma Home with the button above, restart, and add the **Luma Home** integration for the TV.
3. Add a card with `type: custom:luma-home-settings` and press **Pair TV with this Home Assistant** while the TV is on.

Choose the room's controls in that card or under **Luma Home → Configure**.

### With LumaX

Install the APK from the newest [LumaX release](https://github.com/vibribbonee/luma-home-webos/releases?q=lumax) on the Streamer. In LumaX, open **Settings → LG TV** and accept the prompt on the TV. From then on:

- Tap Home for the Streamer, hold it for Room controls. Swap them in **Settings → Remote and assistant**.
- Settings, pinned apps and hidden apps stay the same on both.

[How the link works](docs/direct-link.md) · [LumaX setup](android-native/README.md)

## Home Assistant actions

- `luma_home.notify`: a text overlay.
- `luma_home.show_camera`: a camera overlay for a set time.
- `assist_satellite.announce`: a spoken announcement.

[All actions](custom_components/luma_home/services.yaml) · [Wallpaper credits](src/com.spinoff.lumahome/licenses/wallpapers.txt) · [Icon and library credits](vendor/README.md)

Tested on LG UP78 (43UP78006LB), webOS 6.3.2-425.

## Contributing

Pull requests are welcome. See [Contributing](CONTRIBUTING.md).

[MIT license](LICENSE). OpenAI Codex assisted with development, testing, and documentation.
