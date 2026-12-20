# Direct LG ↔ LumaX link

LumaX (on an Android TV / Google TV Streamer) and Luma Home (on a rooted LG webOS TV) each work on their own,
with or without Home Assistant. When both are present they link **directly over the LAN**, without Home
Assistant, and behave like one product: one Home button, one set of shared preferences, the right overlay on
whichever input is showing.

Home Assistant stays what it is good at — room controls, cameras, Assist, notifications — and keeps routing
the overlays it starts to whichever device is showing. Nothing in the link itself needs it.

## Trust

The LG TV's own network control API ("second screen", the API Home Assistant's LG integration uses) is the
trust anchor. Linking starts on the Streamer:

1. LumaX finds the TV by its SSDP identity (never a fixed IP) and registers with it. The TV shows LG's own
   *Allow this device?* prompt; the person accepts it with the LG remote. LumaX keeps the client key and pins
   the TV's certificate.
2. LumaX learns which HDMI port it is on by asking the TV what is in front while LumaX itself is on screen.
3. LumaX creates a random 256-bit link secret and sends `{id, name, host, port, secret, input}` to the TV
   through that authenticated, pinned channel (`system.launcher/launch` of the Luma overlay with a
   `configure.link` parameter, applied in the background). The TV stores it in `link.json` (mode 0600).

Nothing else can create or change a link: the TV only accepts one through the paired LG channel, and LumaX
only accepts requests signed with the secret.

## TV → Streamer

LumaX runs a small HTTP endpoint on the LAN (default port **47630**). Every request is signed:

```
X-Luma-Link: <link id>
X-Luma-Time: <unix seconds>
X-Luma-Nonce: <16+ random hex chars>
X-Luma-Signature: hex(HMAC-SHA256(secret, time + "\n" + nonce + "\n" + path + "\n" + body))
```

LumaX rejects a request whose time is more than 60 s off, whose nonce it has seen in the last two minutes,
or whose signature does not match. Bodies are JSON, at most 16 KiB.

Every body the TV sends also carries `tv_version` (the Luma Home version installed on the TV). LumaX keeps
the last one and, in **Settings → System → TV app**, says when a newer Luma Home is released and can open the Homebrew
Channel on the TV to install it.

| Path | Body | Effect |
|---|---|---|
| `POST /v1/ping` | `{}` | `{id, name, version, input}` — health check |
| `POST /v1/home` | `{"view": "home" \| "quick"}` | `home`: bring the LumaX launcher to the front. `quick`: show Room controls over the Streamer's picture |
| `POST /v1/settings` | `{"shared": {"values": {...}, "times": {...}}}` | shared settings changed on the TV (also sent in full when Luma Home starts) |

The TV switches its own input with `luna://com.webos.applicationManager/launch` — it does not wait for the
Streamer. If the Streamer does not answer (asleep, unplugged, off the network) the input still switches.

## Streamer → TV

All through the LG API, so it needs nothing installed on the TV beyond what LG ships:

| Need | LG API |
|---|---|
| What is on screen (live) | `com.webos.applicationManager/getForegroundAppInfo` with `subscribe: true` on a kept-open socket |
| Switch input | `tv/switchInput` |
| Launch an LG app | `system.launcher/launch` (through Luma Home when it is installed, so it closes overlays first) |
| Remote keys into LG screens and the Luma quick panel | the pointer input socket (`networkinput/getPointerInputSocket`) |
| Open the LG quick panel | `system.launcher/launch` of `com.spinoff.lumahome.overlay` with `{quick: true}` |
| Long-press OK in the quick panel | relaunch of the overlay with `{remote_key: "ok_hold"}` |
| App list and icons for the Streamer launcher | `com.webos.applicationManager/listLaunchPoints` |
| Shared settings, link address changes | `configure` relaunch of the overlay with `shared` and `link` (applied in the background) |

## Shared settings

Both apps show the same Settings sections, and the room's settings are one set: room name, sensors and controls,
backdrop and picture, idle clock, room widgets, Home button and voice choices, the TV's dock pins and hidden apps.
Each side keeps its own copy with the time of every change, and **the newest change wins**:

- Over the link, without Home Assistant: the TV sends `POST /v1/settings`, LumaX sends `configure.shared`
  (kept in `shared.json` on the TV). When one comes back after being off, they swap their full lists.
- With Home Assistant, changes also go to the Luma Home room there; changes made while it was offline go once it
  is back.
- LumaX leads the apps: its first four TV tiles become the TV's dock. Hiding a TV app on either side hides it on
  both.

The list lives in three places (TV `app.js`, `runtime-config.py`, LumaX `SharedSettings.java`);
`tests/test_shared_settings.py` checks they match each other and Home Assistant.

## What each button does

| Remote | TV shows | Tap Home | Hold Home |
|---|---|---|---|
| Google | Streamer | LumaX launcher | Room controls (LumaX) |
| Google | another input / LG app | TV switches to the Streamer, LumaX launcher opens | LG quick panel over what is showing |
| LG | Streamer | LumaX launcher | Room controls (LumaX) |
| LG | another input / LG app | TV switches to the Streamer, LumaX launcher opens | LG quick panel |

*Swap tap and hold* is one shared preference. Without a link, each device does what it does on its own.

## Failure behaviour

- **Home Assistant down:** everything above keeps working; only HA-backed tiles, cameras and Assist wait.
- **Streamer asleep or off:** the LG Home button still switches input (that wakes it over HDMI-CEC); the LG
  quick panel and launcher keep working.
- **TV unreachable from the Streamer:** LumaX keeps working on its own and says so in its settings. It never
  falls back to showing its own panel when the TV is on another input, because that would pull the TV over
  to the Streamer's input.
- **Address change:** both sides find each other again — the TV by SSDP identity, the Streamer by LumaX
  re-sending its address over the LG channel whenever it changes.
- **Unlink:** from either side. LumaX forgets the TV and its secret; the TV deletes `link.json`.

## Soundbar

A Samsung soundbar with IP control (switched on in the SmartThings app) can sit between the TV and devices such
as game consoles. In **LumaX settings → Soundbar**, LumaX finds it by its permanent device id (zeroconf
`_samsungmsf._tcp`, or a scan of the subnet when that fails), and you name what is plugged into each soundbar
input. Each named input becomes a tile in LumaX and, once linked, in Luma Home on the TV (LumaX sends the setup
over the link, `configure.soundbar` → `soundbar.json`). Choosing a tile switches the TV to the soundbar's input
and the soundbar to that device, both directly; when the soundbar got a new address, it is found again by its id.
Each soundbar input has a sound mode (Game by default) and there is one for the TV and Streamer: whenever the TV changes input (a tile, the Input button, either remote), the soundbar's mode follows.

## HDMI-CEC note

If the Streamer goes to sleep when the TV changes input, the first Google remote press wakes it and Google TV
asks the TV to switch back to it — before LumaX runs. LumaX detects this setting and explains how to turn it
off (*Settings → System → Power & energy* / *HDMI-CEC* on Google TV).
