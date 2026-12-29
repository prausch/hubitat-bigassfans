# Big Ass Fans for Hubitat (local)

A Hubitat driver for Big Ass Fans ceiling fans on **firmware 3.x**: Haiku, i6 and es6. It talks to
the fan over your own network, with no cloud, account or bridge.

**Status: beta (0.9.0).** Tested on one fan, a Haiku H/I on firmware 3.3.7 without a light.
Light control has only been tested against a simulated fan, and changes from outside Hubitat were tested by
sending them over the network, not with the remote. Reports from other models are very welcome, in the
[Hubitat forum thread](https://community.hubitat.com/t/beta-big-a55-fans-i6-local-haiku-i6-and-es6-on-firmware-3-x/168441) or as a GitHub issue.

## What it does

- On, off, Auto, and all seven speeds
- Direction, Whoosh and Eco
- Light on/off and brightness, as a separate device, if the fan reports a light
- Motor speed (rpm) and the fan's temperature reading
- Picks up changes made with the remote or the Big Ass Fans app
- Reconnects by itself after the fan or the network drops out
- Works with Hubitat's HomeKit Bridge as a fan

Not supported: light color temperature, separate up and down lights, sleep mode, schedules, and
fans on the older SenseME firmware (1.x and 2.x).

## Install

You need Hubitat platform 2.5.1 or later.

1. Reserve an IP address for the fan in your router.
2. In Hubitat, open **Drivers Code**, choose to add a driver, import
   `https://raw.githubusercontent.com/prausch/hubitat-bigassfans/main/bigassfans-i6.groovy`, and save.
3. Go to **Devices > Add device > Virtual**, select **All**, and pick **Big Ass Fans i6 (local)**.
4. Open the new device's **Preferences**, enter the fan's IP address, and save.

`connection` changes to `ok` within a few seconds. If the fan has a light, a second device named
"<your fan> Light" appears.

## Speeds

The fan has seven speeds; Hubitat has five named ones.

| Fan speed | 1 | 2 | 3 | 4 | 5 | 6 | 7 |
|---|---|---|---|---|---|---|---|
| Hubitat name | low | medium-low | medium-low | medium | medium-high | medium-high | high |
| Set by that name | yes | yes | | yes | | yes | yes |
| Level | 14% | 29% | 43% | 57% | 71% | 86% | 100% |

`setLevel` (0-100%) and `setFanSpeed` (0-7) reach all seven.

## Good to know

- **Auto:** `switch` is `on` whenever the fan is in Auto, even if the blades aren't turning. `rpm` shows
  whether they are. It is read after each change and at every poll, so it can lag by a few minutes.
- **Direction:** the driver stops the fan, waits until the motor reads 0 rpm, then reverses it and leaves
  it off. This can take up to two minutes. Check your fan's manual before running it in reverse.
- **Hub load:** Hubitat describes its raw socket feature as alpha. The driver holds one connection per fan.
  If your hub misbehaves, disable the fan's device first.
- **Security:** the fan accepts commands from anything on your network, with or without this driver.

## Troubleshooting

- **`connection` is `down`:** check the IP address, and that TCP port 31415 on the fan is reachable from the
  hub. The driver retries after 1 second, then at growing intervals up to 5 minutes. **Initialize** retries now.
- **No light device:** check that "Create a light device" is on in Preferences, then use **Refresh**. If the
  fan does have a light, please open an issue.
- **Reporting a problem:** turn on debug logging, repeat the problem, and include the log, fan model and firmware.

## Testing without a fan

`tools/fake_fan.py` pretends to be a fan with a light. Run it on any computer with Python 3.8 or later and
point a Hubitat device at that computer's IP address.

## Credits

The protocol was worked out by others. This driver relies on:

- [aiobafi6](https://github.com/jfroy/aiobafi6) by Jean-Francois Roy (Apache-2.0)
- [smartthings-drivers](https://github.com/ST-SmartHome/smartthings-drivers) (MIT), a SmartThings driver for Haiku fans
- [homebridge-i6-bigAssFans](https://github.com/oogje/homebridge-i6-bigAssFans) (MIT)

Other Hubitat options: [vcrisler's i6 driver](https://github.com/vcrisler/bigassfan_hubitat_i6), and
[draperw's Matter driver](https://github.com/draperw/Hubitat/tree/main/drivers/BAF-Matter) for fans with Matter.

Written with the help of Claude Code. Not affiliated with or endorsed by Big Ass Fans.

MIT License, see [LICENSE](LICENSE).
