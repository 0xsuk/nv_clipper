# NV Clipper Android

Android app for running the NV Clipper CAN dashboard directly on a Pixel 9a with an SLCAN/serial USB-CAN adapter.

## Current Scope

Implemented:

- Detect USB-CAN adapter from Android USB Host
- Request Android USB permission
- Open USB serial port
- Initialize SLCAN at 500kbps with `C\r`, `S6\r`, `O\r`
- Read SLCAN frames from the adapter
- Decode RPM from CAN IDs `0x124` and `0x13F`
- Prefer `0x124`, with `0x13F` fallback if primary data is stale
- Decode parking brake from CAN ID `0x3D0`, byte 1: `0x40` is ON, `0x00` is OFF
- Show a compact portrait dashboard on the Pixel 9a
- Switch to a two-column landscape dashboard on a wide/external display
- Keep screen awake

- Open by itself on an external monitor and limit that monitor to chosen apps (see "External Monitor")

Still placeholder:

- Average fuel economy is fixed at `28.6 MPG`, same as the existing UI
- Warning text is fixed, same as the existing UI
- Headlight display is present, but decode is not implemented because the exact bit mapping is not confirmed in code yet

## Pixel 9a Test Flow

1. Install and open the app from Android Studio.

2. Connect the SLCAN USB-CAN adapter to the Pixel 9a through USB-C OTG.

3. Tap `Scan`.

4. Select the USB device if more than one is listed.

5. Tap `Permission` and approve the Android USB dialog.

6. Confirm the USB panel shows something like:

```text
USB visible: YES
Permission: GRANTED
Serial driver: CdcAcmSerialDriver
Ports: 1
```

7. Tap `Connect`.

8. The app sends:

```text
C\r
S6\r
O\r
```

9. If CAN frames arrive, the status should change from waiting to RPM data, for example:

```text
124 805 rpm
```

10. The `Frames` panel should show recent decoded SLCAN frames:

```text
124: 00 0C 93 00 00 00 26 00
13F: 00 0C A5 00
```

## Decode Rules

RPM uses the same rule as `src/vehicle_ui.py`:

```text
rpm = ((data[1] << 8) | data[2]) / 4
```

Parking brake uses the same rule as `src/vehicle_ui.py`:

```text
0x3D0 data[1] == 0x40 -> ON
0x3D0 data[1] == 0x00 -> OFF
```

## External Monitor

`MonitorGuardService` is an accessibility service. It needs Android 13 or later, and only affects the external monitor, never the phone screen.

- Opens NV Clipper on the monitor when it is connected
- Covers the system taskbar with its own bar: Back, NV Clipper and the allowed apps. The all-apps button is hidden
- Brings NV Clipper back when any other app or the home screen opens on the monitor
- Uses only the package name of opened windows. It does not request window content

Allowed by default: Google Maps and YouTube Music. Change them on the phone with `Monitor apps`.

Turn it on once in Settings > Accessibility > `NV Clipper モニター`. It stays on after a reboot, but not after a force stop or uninstall.

If the monitor stays black depending on the plug order, see [../doc/monitor-edid-fix](../doc/monitor-edid-fix/README.md).

## Troubleshooting

If USB is visible but the app says `Serial driver: NOT FOUND`, the adapter is probably not running SLCAN/CDC ACM firmware. `candleLight` / `gs_usb` is good for Linux SocketCAN, but this Android app expects SLCAN over USB serial.

If `Connect` succeeds but RPM never appears, check the CAN side separately:

- Adapter is connected to vehicle CAN high/low correctly
- CAN ground is correct
- Vehicle ignition state is producing frames
- Adapter bitrate is actually 500kbps, matching `S6`
- SLCAN firmware accepts `O` open mode

If reading works but values are wrong, capture the `Frames` panel and compare with the known examples:

```text
0x124: 00 0C 93 00 00 00 26 00 -> 804.75 rpm
0x13F: 00 0C A5 00             -> 809.25 rpm
```

## Build

Open the `android/` directory in Android Studio and run the `app` configuration on the Pixel 9a.

The project uses:

- Java Activity
- Android USB Host API
- `com.github.mik3y:usb-serial-for-android:3.8.1`

## Voice Music Requests

The microphone button in the monitor bar plays a song or one of your own playlists in YouTube Music.

1. The clip (10 s at most) goes to OpenAI `gpt-transcribe`, with the playlist names as keyword hints.
2. `gpt-6-luna` picks a playlist name or "artist title" and a short reply, which the phone reads aloud.
3. A song is searched with the YouTube Data API and the model picks one of twenty results, because the first is often a cover; a playlist ID comes from the stored list.
4. `https://music.youtube.com/watch?v=ID` (or `?list=ID`) is opened on the monitor, which starts playback.

It also handles playback ("next", "three songs back", "stop", "resume") through media keys, the volume ("10% louder", "volume 50%"), and picks inside a
playlist or the liked songs ("liked this week", "Queen songs I liked", "the last song of X"). For these the model calls
`find_songs` with conditions only, and the app searches and plays, so song names are not sent. Names go to the model only
when it has to read them to choose. Likes are kept in `files/likes.json`; new ones are read each time, all of them daily.

- YouTube Music ignores the position in a playlist link, so picked songs are opened as a temporary playlist made by the
  undocumented `youtube.com/watch_videos?video_ids=...` (50 songs at most).
- To test without speaking, write `cache/request.txt` with `adb shell run-as com.nvclipper.android` and press the button.

The app stops after 100 requests a day. Limits and models are constants in `MusicAssistant.java`.

Setup, in "Monitor apps" on the phone:

- OpenAI key: Restricted, with only "Model capabilities" set to Request. Turn off auto-reload and set a hard spend limit.
- YouTube key: an API key restricted to YouTube Data API v3 (100 searches a day).
- Playlists: in the same Google Cloud project, set up Google Auth Platform (External, published) and create an
  Android OAuth client with package `com.nvclipper.android` and the SHA-1 of the signing key. No client ID goes in the app.
  A build signed with another key needs its own client. Then press the import button once. The list is refreshed when the
  microphone is used. Playlists by other people can be added by hand as "name link".

`MEDIA_PLAY_FROM_SEARCH` was tried first, but YouTube Music only shows the results and does not play.

Keys stay in the app's private storage. Never commit them.
