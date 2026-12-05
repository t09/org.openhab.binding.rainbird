# RainBird Binding für openHAB (WaterBird)

<img width="200" height="200" alt="WaterBird" src="https://github.com/user-attachments/assets/b6e9e34c-eb24-4b19-b3b4-fa17cd56cab0" />

Inofficial Binding for openHAB for RainBird controllers.

## Contribution
[allenporter/pyrainbird](https://github.com/allenporter/pyrainbird) - Thanks for this great work.

## Requirements

* **openHAB 5.0.0 or newer (5.x)** — bundle imports use `[5.0,6)` and no Jetty or Java EE (`javax.servlet` / `javax.ws.rs`) dependencies, so it remains compatible with openHAB 5.0 through 5.3+.
* **Java 21**

## Features

* Connects RainBird controllers in your LAN (only tested with ESP-TM2)
* Automatic discovery of the controller as a **Bridge Thing**
* Reads controller information:
  * Number of programs, basic schedule summary, controller time
  * Rain delay, seasonal adjust, active program / active station
* **Dynamic channels for irrigation zones**
  * For each zone: *Active*, *Duration* and *Remaining*
* Start/stop individual zones directly from openHAB

## Supported Things

| Thing Type ID      | Name                 | Description                                                    |
|--------------------|----------------------|----------------------------------------------------------------|
| `rainbird:bridge`  | Rain Bird Controller | Represents a Rain Bird controller                              |

## Discovery

The LNK2 / LNK3 WiFi stick is discovered automatically via **SCAN** button on the local network (`RainBird.localdomain`, `RainBird.local`, `RainBird` with active `/stick` endpoint verification) or you can enter the IP manually.
It appears in the Inbox as **Rain Bird Controller (&lt;IP&gt;)**.
After moving from inbox you have to enter your password.

## Bridge Configuration

The exact field names may differ slightly by openHAB version, but conceptually you configure:

| Parameter           | Required | Description                                                      |
|---------------------|----------|------------------------------------------------------------------|
| IP / Host           | yes (for manual creation) | Hostname, IP address, or full URL (e.g. `https://192.168.1.50:8443/stick`) |
| Port                | optional | TCP port (`443` for HTTPS, `80` for HTTP; default `443`)         |
| Password            | yes      | Device password as printed on the LNK stick                      |
| Allow self-signed certificates | optional | Trust self-signed TLS certs on local HTTPS sticks (`true` by default for LNK2/LNK3 LAN sticks) |
| TLS certificate fingerprint    | optional | Read-only & masked; automatically learned on first HTTPS connection and stored encrypted (`AES-256-GCM`). Verified against the stick on every config change — recreate the Thing when replacing the stick |
| Poll interval       | optional | Status polling interval in seconds (default `30`, min `5`)       |
| Countdown interval  | optional | Local `zoneRemainingX` countdown tick interval in seconds (`0`–`60`, default `1`; set `0` to disable intermediate ticks and rely on controller polls only) |
| Request timeout     | optional | HTTP timeout in milliseconds (default `15000`, min `1000`)       |

On initial Thing setup, the binding queries Rain Bird's `phone-api` **once** to populate `controller.city` (and `controller.customStationName` if synced via Rain Bird Cloud), after which all polling and zone control runs strictly locally in the LAN.

After the bridge goes ONLINE, the binding queries the controller, detects how many zones are configured and **automatically creates channels** for each one.

---

## Channels

### Controller / Bridge Channels

These channels are provided directly by the `rainbird:bridge` Thing:

| Channel ID        | Item Type            | Description |
|-------------------|----------------------|-------------|
| `networkUp`       | Switch (read-only)   | Local Wi-Fi / LAN connectivity status |
| `internetUp`      | Switch (read-only)   | Controller cloud connectivity status |
| `wifiSignal`      | Number:Dimensionless | Wi-Fi signal quality in `%` (converted from RSSI dBm) |
| `wifiSsid`        | String               | Connected Wi-Fi SSID |
| `wifiMac`         | String               | Stick MAC address |
| `programCount`    | Number               | Number of irrigation programs configured in the controller |
| `scheduleSummary` | String               | Text summary of the current irrigation schedule (if available) |
| `controllerTime`  | DateTime             | Current controller time |
| `rainDelay`       | Number:Time          | Remaining rain delay in days (`d`) |
| `seasonalAdjust`  | Number:Dimensionless | Seasonal adjustment factor in percent (`%`, `UNDEF` when controller reports `0xFFFF`, e.g. ESP-TM2) |
| `activeStation`   | Number               | Currently running station / zone number (`0` = none) |
| `lastPoll`        | DateTime             | Timestamp of the last successful status poll |
| `programSelector` | String               | Start/stop a stored program (`A`, `B`, `C`, `D`, `STOP`) |
| `manualZoneSelector` | String            | Manual zone command (`ZONE<n>_ON`, `ZONE<n>_OFF`) |
| `zoneCount`       | Number               | Number of zones detected on the controller |

### Dynamic Zone Channels

Once the bridge is ONLINE and the controller has reported its configuration, the binding **dynamically creates three channels per zone** directly on the bridge:

For zone `X`:

| Channel ID             | Item Type | Description |
|------------------------|-----------|-------------|
| `zoneActiveX`          | Switch    | `ON` starts zone `X` with the configured duration, `OFF` stops watering immediately |
| `zoneDurationX`        | Number    | Requested watering duration for zone `X` in **seconds** |
| `zoneRemainingX`       | Number    | Remaining watering time for zone `X` in **seconds** — counts down locally according to `countdownInterval` (default **1 second** for live openHAB UI updates, or `0` to disable intermediate ticks), stays synchronized with coarse 60-second controller updates (e.g. ESP-TM2) without jumping backward, stops immediately on `OFF`/`STOP`, and triggers a status verification poll upon reaching `0` |

Example channel IDs produced at runtime:

* `zoneActive1`, `zoneDuration1`, `zoneRemaining1`
* `zoneActive2`, `zoneDuration2`, `zoneRemaining2`
* …
* `zoneActive6`, `zoneDuration6`, `zoneRemaining6`

These channels appear automatically after the initial controller poll – there is no need to define them by hand.

Internally the binding maintains the duration in **minutes** for compatibility with the Rain Bird API, and exposes **seconds-based Number items** for both `zoneDurationX` and the live `zoneRemainingX` countdown so that both:
* openHAB UI / HABPanel / neoHAB countdown items (with optional `log4j2.xml` filter if you want to silence 1-second `events.log` entries while keeping the UI countdown running)
* Apple HomeKit (`Valve` accessory type `Irrigation` with `Valve.Active`, `Valve.InUse`, `Valve.Duration`, and `Valve.RemainingDuration`)
work out of the box.

#### HomeKit `Valve` Example (`*.items`)

```text
Group gZone1 "Zone 1" {homekit="Valve" [homekitValveType="Irrigation"]}
Switch    RainBird_Zone1_Active    "Zone 1 Aktiv"       (gZone1) {channel="rainbird:bridge:controller:zoneActive1", homekit="Valve.Active, Valve.InUse"}
Number    RainBird_Zone1_Duration  "Zone 1 Dauer [%d s]" (gZone1) {channel="rainbird:bridge:controller:zoneDuration1", homekit="Valve.Duration" [minValue=60, maxValue=5940, step=60]}
Number    RainBird_Zone1_Remaining "Zone 1 Rest [%d s]"  (gZone1) {channel="rainbird:bridge:controller:zoneRemaining1", homekit="Valve.RemainingDuration"}
```

*Note: Slider needs to be done as custom widget and is not implemented*

## Building Locally

Run Maven with **Java 21** from the repository root:

```bash
mvn -B clean package
```

Deploy the resulting OSGi bundle `target/org.openhab.binding.rainbird-5.2.3.jar` to your openHAB `addons` directory.

## Debug
* `log:set DEBUG org.openhab.binding.rainbird`
* `log:set DEBUG org.openhab.binding.rainbird.internal`
* `log:set INFO org.openhab.binding.rainbird.internal.handler`
* `log:set INFO org.openhab.binding.rainbird.internal.net`
* `log:tail` or `log:tail | grep -i rainbird`

## not implemented
* option to skip zones
* option to de/activate a zone
* manually add/remove zone from controller

## known limitations
* This is an experimental binding [BETA]
* Tested primarily with ESP-TM2 + LNK2 / LNK3 WiFi modules
* debugging is not guaranteed

## Donations
BTC: 3EaR4sURisXD2pjCToscZAwgFTNXZNXj95
