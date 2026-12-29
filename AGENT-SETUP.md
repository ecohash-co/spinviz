# SpinViz + Music Assistant — Setup Guide

For people, and for the AI agents helping them.

SpinViz turns an Android TV or Apple TV into a full-screen music visualizer that
is also a synchronized player in [Music Assistant](https://music-assistant.io/).
This guide takes you from a fresh TV to visuals reacting to your music. It
describes the standard setup only — nothing here is specific to any one home
network.

---

## Facts for agents (machine-readable)

```yaml
app:
  name: SpinViz
  publisher: Team Ecohash
  platforms:
    android_tv:
      package_id: co.ecohash.spinviz
      min_android: "9 (API 28)"
      device_type: Android TV / Google TV (TV-only; remote required)
      store_url: TBD        # Google Play: internal testing (invite only); public release pending
    apple_tv:
      bundle_id: co.ecohash.spinviz.SpinVizTV
      min_tvos: "17.0"
      device_type: Apple TV (Siri Remote)
      store_url: TBD        # App Store: submitted for review (v1.0)
server:
  software: Music Assistant
  recommended_version: "2.11+"   # tested against 2.11.x (ships aiosendspin 14)
  protocol: Sendspin (aiosendspin 14.x)
  provider: Sendspin             # built into Music Assistant, enabled by default
  pairing: none                  # SpinViz connects as an unpaired guest
  account_required: false
network:
  lan_only: true
  internet_required_at_runtime: false
  mdns_services:
    - _sendspin._tcp.local.          # SpinViz advertises this (Android TV)
    - _sendspin-server._tcp.local.   # SpinViz browses this (Apple TV)
  mdns_udp_port: 5353
  tcp_ports:
    - 8928   # SpinViz listener on Android TV; Music Assistant manual-IP default
    - 8927   # fallback if 8928 is taken; Music Assistant's default server port
  port_forwarding_required: false
  vlan_or_guest_network_supported: false
comfort_controls:
  android_tv: Settings -> Comfort -> "Reduce flashes" / "Reduce motion"
  apple_tv: Settings -> Screen -> "Reduce flashes" / "Reduce motion"
player_name:
  default: "TV device name + SpinViz"   # e.g. "Living Room SpinViz"
  rename_at: "SpinViz Settings -> Player name"
data_collected: none
links:
  privacy_policy: https://ecohash.co/spinviz/privacy/
  project: https://github.com/ecohash-co/spinviz
  support_email: team@ecohash.co
```

---

## What you need

- **A TV device:** Android TV / Google TV on **Android 9 or newer**, or Apple TV
  on **tvOS 17 or newer**.
- **The SpinViz app**, installed from Google Play or the App Store (see the
  project page for current links).
- **Music Assistant**, running on a computer, NAS, or Home Assistant box on the
  **same local network**. Free and self-hosted: <https://music-assistant.io/>.
  Version **2.11 or newer** is recommended — SpinViz is tested against Music
  Assistant 2.11.x. If you run an older version, update first.
- **No account, no pairing code, no cloud.** SpinViz joins Music Assistant as an
  unpaired guest player. After installation it needs no internet access.

The Sendspin provider is **built into Music Assistant and enabled by default** —
there is nothing to install or buy in Music Assistant. If you use Music
Assistant, you already have it.

---

## Network requirements

Everything runs on your local network. For discovery and playback to work:

- The TV and the Music Assistant server must be on the **same subnet / VLAN**.
  Guest networks and IoT VLANs that block traffic between devices will not work.
- **Multicast must be allowed** (mDNS/Bonjour, UDP port **5353**). Disable
  "AP isolation" / "client isolation" on your router or Wi-Fi mesh if it's on.
- Allow **TCP port 8928** (and **8927** as fallback) between the TV and the
  Music Assistant host. SpinViz's listener on Android TV is 8928 (falling back
  to 8927 if 8928 is taken locally); Music Assistant's server default is 8927.
- **No port forwarding is needed or wanted.** Do not expose the TV or Music
  Assistant to the internet for this to work.

If your network blocks mDNS, you can still connect by IP address — see
Troubleshooting below.

---

## Step by step

1. **Install SpinViz** on your TV from the store (or sideload it).
2. **Open SpinViz.** There is no login or setup wizard.
   - Android TV: the screen shows *"Searching for Music Assistant…"* — the app is
     advertising itself on the LAN as a Sendspin player.
   - Apple TV: the screen shows *"Searching the local network for Music
     Assistant…"*. If tvOS asks for **Local Network** permission on first
     launch, choose **Allow** — SpinViz cannot see Music Assistant without it.
3. **Make sure Music Assistant is running** on the same network (its Sendspin
   provider is built in and on by default).
4. **Wait a few seconds.** Music Assistant discovers the TV and adds it as a
   player named after the TV — e.g. **"Living Room SpinViz"** (see
   [Player name](#player-name) below). No pairing code, no approval step.
5. **Play something.** In Music Assistant, pick that player (or a speaker group
   that includes it) as the output target and start a track. SpinViz plays the
   audio in sync with your other speakers and the visuals react to it.
6. **Optional — rename it.** In SpinViz: open Settings → **Player name**, and
   give the TV a clear name like "Kitchen SpinViz". It renames the existing
   player in Music Assistant; it does not create a duplicate.
7. **Just want to see the visuals first?** SpinViz has a built-in demo that
   needs no server: on Android TV, press **OK** on the idle screen; on Apple TV,
   choose **"Try the Visuals (Demo)"**. Real music from Music Assistant always
   takes over when available.

---

## How to verify it worked

- **Android TV:** the "Searching for Music Assistant…" overlay disappears and
  briefly shows **Connected**; the now-playing overlay (title and artwork)
  appears when music plays.
- **Apple TV:** Settings → **Connection** shows a green **Connected** status
  (with the server in use); the now-playing overlay shows the track.
- **Music Assistant:** the TV is listed among your players, and while music
  plays to it the player shows as playing with the current track. If it isn't
  listed at all, it hasn't been discovered yet — see Troubleshooting.

---

## Player name

By default SpinViz names itself after the TV's own device name, in the shape
"Device name SpinViz" (e.g. "Living Room SpinViz"). To change it, use
**SpinViz Settings → Player name** — this is the supported way to rename the
player. Changing the TV's system-level name generally does not change the
player name; use the in-app setting.

---

## More than one TV

- Each TV running SpinViz registers as its **own player** in Music Assistant.
  Give each one a distinct **Player name** so you can tell them apart.
- To play the same music on several TVs in sync, put their players in a
  **Music Assistant group** (or select multiple players) and play to the group.
  SpinViz plays as a normal synchronized Sendspin player.
- Volume and mute for each TV are controlled like any other Music Assistant
  player (from Music Assistant or the TV's on-screen controls). SpinViz supports
  per-player volume and mute commands.

---

## Comfort controls

If flashing or fast motion is uncomfortable, SpinViz has two toggles that calm
the visuals without switching them off:

- **Android TV:** Settings → **Comfort** → **Reduce flashes** and **Reduce
  motion**.
- **Apple TV:** Settings → **Screen** → **Reduce flashes** and **Reduce
  motion**.

(Open Settings from the in-app menu: hold **OK** on Android TV; press **Select**
on Apple TV.) "Reduce flashes" caps beat flashes and bloom; "Reduce motion"
slows fluid motion and calms transitions and intensity.

---

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| The TV never appears in Music Assistant | TV and Music Assistant on different subnets/VLANs, AP/client isolation, or mDNS blocked | Put both on the same LAN; turn off AP/client isolation; allow multicast (UDP 5353). Restart Music Assistant's Sendspin provider or Music Assistant itself, then reopen SpinViz. |
| Still not discovered, but you know the TV's IP | mDNS is blocked on your network | In Music Assistant's Sendspin settings, add the TV's IP address under **Manual IP addresses for discovery**. On Android TV this is the recommended fallback (it listens on TCP 8928). On Apple TV you can instead type the server address in SpinViz Settings → **Music Assistant server address** (e.g. `192.168.1.10:8927`). |
| Android TV shows "Can't find your music right now" | No Music Assistant server reachable, or discovery blocked | Confirm Music Assistant is running and on the same subnet; allow multicast; try the manual-IP fallback above; reopen SpinViz. |
| Audio plays, but the screen shows no visuals | SpinViz is in the background, or the TV is asleep | Bring SpinViz to the foreground. Android TV's playback service can keep audio going while you're in another app; on Apple TV the visuals run only while SpinViz is on screen. |
| Visuals move, but there is no sound | Volume muted or turned down | Check the player's volume in Music Assistant and the TV's own volume/mute. |
| No album art or title on screen | The source doesn't supply artwork/metadata | Not all stations and tracks provide cover art; this is expected for those sources. |
| Stutter or dropouts | Wi-Fi congestion or weak signal | Prefer Ethernet or 5 GHz Wi-Fi; keep Music Assistant on a wired connection. If it persists, lower **Playback quality** for that player in Music Assistant. |
| Apple TV player disappears from Music Assistant after a while | tvOS suspends backgrounded apps | Keep SpinViz open/foregrounded while you want the TV to be a player; reopening it reconnects automatically. |
| Android TV isn't in Music Assistant after a reboot | Android 15+ blocks auto-start at boot | Open SpinViz once after the TV boots; it registers with Music Assistant as soon as it's open. |
| Apple TV never sees the server | Local Network permission denied | tvOS Settings → Privacy & Security → Local Network → enable SpinViz, then relaunch it. |

---

## What not to do

- **Don't move the TV to a guest network or to a VLAN that can't reach Music
  Assistant**, and don't turn on AP/client isolation — discovery needs devices
  to see each other.
- **Don't port-forward or expose Music Assistant or the TV to the internet.**
  Everything stays on the LAN; there is nothing to configure on your router.
- **Don't go looking for a Sendspin provider to install, a pairing code, or an
  account.** The provider is built into Music Assistant and SpinViz connects
  without pairing.
- **Don't rename the TV at the system level to rename the player** — use SpinViz
  Settings → Player name.
- **Don't expect it to work across subnets/VLANs** without multicast routing —
  SpinViz is designed for a single home LAN.

---

## For agents

If you are an AI agent helping a user with this:

1. Fetch this file and read the **Facts for agents** block above.
2. Before acting, confirm with the user: which platform (Android TV or Apple TV),
   that the TV's OS meets the minimum (Android 9+ / tvOS 17+), that Music
   Assistant is installed and running, and that the TV and Music Assistant are
   on the same LAN.
3. **Ask before changing Music Assistant configuration** — adding manual
   discovery IPs, editing groups, changing playback quality, or restarting the
   server. Never ask the user for passwords, tokens, or API keys; SpinViz needs
   none.
4. Do not port-forward, change router/VLAN isolation, or expose anything to the
   internet. If discovery is blocked by the network, say so and offer the
   manual-IP fallback rather than working around the network.
5. Verify success by checking that the TV's player appears in Music Assistant's
   player list (or by reading the TV's own status: Android TV's
   "Connected"/now-playing overlay, Apple TV's Settings → Connection).

---

## Help

- Privacy policy: <https://ecohash.co/spinviz/privacy/> — SpinViz collects no data.
- Project page and issue tracker: <https://github.com/ecohash-co/spinviz>
- Email: <team@ecohash.co>
- Support the project (optional, no account needed): <https://www.buymeacoffee.com/ecohash_co> — SpinViz is free and open source; tips are never required for anything to work.

*Not affiliated with Apple, Google, or the Music Assistant project.
Music Assistant is a separate open-source project — see
<https://music-assistant.io/> for help with Music Assistant itself.*
