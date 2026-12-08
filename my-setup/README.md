# My setup: Chromecast with Google TV + Hisense VIDAA TV + PC, one game controller

This branch is [cleanyourtv](https://github.com/Gathin23/cleanyourtv) (MIT) plus my own launcher changes, and
this folder holds everything else that is applied in my living room. Addresses, the PC token and MAC
addresses are left out: put your own in where you see `<pc-ip>`, `<pc-mac>`, `<token>` or `CC_HOST`.

## What is applied

**Chromecast with Google TV (Android 14), launcher 3.6**
- Debloated with cleanyourtv: the 17 packages in [`chromecast/disabled-packages.txt`](chromecast/disabled-packages.txt)
  are disabled (never uninstalled; `tools/restore.sh` brings them back). The stock launcher is one of them.
- Keep `com.google.android.tungsten.setupwraith` enabled: casting fails with "Untrusted device" without it.
- The cleanyourtv launcher (`com.gathin.tvhome`, built from this branch) is Home, with its accessibility
  helper `InputKeyService` on. It remaps remote and controller buttons (`app_keys`).
- Theme: [`theme/config.example.json`](theme/config.example.json) (the real one also has a wallpaper).

**Hisense VIDAA TV** (not Android, so it is controlled over its local MQTT remote API, port 36669)
- HDMI1 = PC, HDMI2 = Chromecast.
- The launcher's Hisense bridge (in `InputKeyService`) finds the TV on the network by itself and:
  - sends the TV's own Netflix button to Stremio and Prime Video to YouTube, on the Chromecast;
  - sends the Shahid button to the Chromecast's Home, unless the TV is on another input (the PC);
  - sends controller volume and mute to the TV itself.

  It pings the TV, so a TV that went to standby or lost power is noticed (about 8 s after a button press,
  within 30 s when idle), and it connects again by itself (at once when a button asks for the TV). While the
  TV is away, volume and mute fall back to
  the Chromecast; an input change is sent if the TV is back within 20 s (after 2 s of waiting a message says
  "TV not reachable, trying…"), else a second message says it was not.
  `adb logcat -s HisenseBridge` shows why, also when the TV wants pairing again.
- [`tv/hisense.py`](tv/hisense.py) controls the TV from the PC: `info`, `key KEY_POWER`, `source HDMI1`.
  It needs `paho-mqtt` and the TV's client certificate in `tv/keys/`: the same public certificate the
  launcher carries in `launcher/app/src/main/res/raw/hisense_client_*.pem` (from the open-source Hisense remote projects). It uses a different client ID from the
  launcher, so both can stay connected. The first time, run `hisense.py pair` and type the code the TV shows.
  A TV that is off or still starting is tried for 10 s (`HISENSE_WAIT=<seconds>` changes that). On failure it
  prints one line saying why and exits 1. `pc-display` runs it in the background with a 25 s wait; when the
  TV did not take the input, the reason goes to `~/.cache/pc-display/tv-input.log`.

**PC (CachyOS, GNOME, Wayland)**
- [`pc/chromecast-sleep-endpoint.py`](pc/chromecast-sleep-endpoint.py), a user service on port 8377
  ([`pc/chromecast-sleep.service`](pc/chromecast-sleep.service)). It answers only paths that carry the token
  from `~/.config/chromecast-sleep/config` ([`pc/config.example`](pc/config.example)):
  - `/sleep/<token>` suspends the PC;
  - `/display/tv|desk|toggle/<token>` runs `pc-display`.
- [`pc/pc-display`](pc/pc-display) switches between two screen layouts with `gdctl`, and the TV input with
  `hisense.py`:
  - `tv`: desktop on the TV only (HDMI-1); the TV goes to HDMI1;
  - `desk`: laptop + Philips monitor; the TV goes back to the Chromecast;
  - `toggle`: swaps the two (always `tv` within 90 s of waking from sleep).

  Outside GNOME (Steam Game Mode, the login screen) only the TV input switches, and `toggle` flips the input
  `pc-display` set last. In GNOME a failed layout (a screen off) leaves the TV input alone.
- GNOME shortcut **Super+F8** runs `pc-display toggle`.
- Wake-on-LAN is on for the wired card (`ethtool -s <card> wol g`).
- The firewall allows port 8377 from the LAN only.

## Controller map (8BitDo Ultimate, Bluetooth, on the Chromecast)

| Button | Tap | Hold |
|---|---|---|
| A / B | OK / Back | |
| D-pad, left stick | move | |
| Home (star / Xbox) | standby | power menu (let go before 3 s) |
| Menu (right small) | launcher Home | |
| View (left small) | Android Menu | |
| LT / RT | TV volume down / up | repeats |
| L3 (left stick click) | mute the TV | |
| R3 (right stick click) | play / pause | |
| L3 + R3 together | wake the PC (Wake-on-LAN) | |
| X | TV to Chromecast + Stremio | |
| Y | TV to Chromecast + YouTube | |
| LB | wake the PC + switch PC mode: TV only, then laptop + Philips | rewind |
| RB | TV to Chromecast + Home; PC to laptop + Philips | fast forward |

The D-pad cannot be remapped on the Chromecast: it arrives as stick movement, not as buttons.

When LB or RB is pressed again within 2 seconds, the request to the PC is not sent again, so mashing switches the
PC screens once (the wake packet and the TV input still go out on every press). The Chromecast shows a short
message while the PC is still waking ("Waiting for the PC…", again on a later press that finds the first one
still unanswered), and when the PC answers with an error or does not answer.

## The launcher changes on this branch

All in `launcher/`, each off unless a theme or `config.xml` uses it:
- Hisense VIDAA bridge with TV auto-discovery (`hisense_host=auto`).
- Game controller as a remote: action words `playpause`, `rewind`, `fastforward`, `next`, `previous`,
  `volup`, `voldown` (volume repeats while held), `mute`, `sleep`, `powermenu`.
- Two-button combos `KEY+KEY:target`; a combo button pressed alone still runs its own entry.
- Targets `wol:<mac>`, `tvsource:HDMI1`, `http://host:port/path`, and several targets in a row: `a ; b`.
- An `http://` request is sent at most once: it waits up to 45 s for a PC that is waking, never repeats a request
  the PC already got, and drops presses of the same button that come within 2 s (a burst).
- Held buttons are forgotten when the controller disconnects or the screen goes off, so a lost release cannot
  leave a combo half pressed.

## Setting it up again

1. Chromecast: Settings > System > Developer options > Wireless debugging on, then pair the PC:
   `adb pair <chromecast-ip>:<pairing port> <code>`. After that, `CC_HOST=<chromecast-ip> chromecast/cc-adb.sh`
   connects and prints the serial; always use `adb -s <serial>`.
2. Debloat and install the launcher with cleanyourtv's `PROMPT.md` and `launcher/build-and-install.sh`
   (JDK 17; `./gradlew testReleaseUnitTest lintRelease assembleRelease` in `launcher/`).
3. Theme: copy `theme/config.example.json` to a theme folder as `config.json`, fill in the placeholders, and
   push it with `TV_HOST=<chromecast-ip> tools/theme.sh <folder>`. After a theme push or a new install, turn
   the helper off and on so it rereads the buttons:
   `adb -s <serial> shell "settings put secure enabled_accessibility_services '\"\"'; settings put secure enabled_accessibility_services com.gathin.tvhome/.InputKeyService"`.
4. Controller: hold the 8BitDo's pair button in Bluetooth mode and pair it in the Chromecast's
   Settings > Remotes & Accessories.
5. PC: copy `pc/pc-display` and `pc/chromecast-sleep-endpoint.py` to `~/.local/bin/`, the service file to
   `~/.config/systemd/user/`, the config to `~/.config/chromecast-sleep/config`, then
   `systemctl --user enable --now chromecast-sleep.service`. `pc-display` expects `hisense.py` in
   `~/Projects/chromecast-hisense-setup/vidaa-control/` with its venv; change `VIDAA` at its top otherwise.
