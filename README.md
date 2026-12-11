# wifimonitor

A small Java program that runs on a Raspberry Pi and logs Wi-Fi internet outages. It checks connectivity over Wi-Fi only, while all other traffic on the Pi stays on ethernet, and writes a timestamped record of every outage to a monthly log file.

## How it works

- Every 3 seconds, the program pings `1.1.1.1` (Cloudflare) and `8.8.8.8` (Google) through the Wi-Fi interface (`ping -I wlan0`). A check fails only if neither host replies.
- After 4 consecutive failed checks, the connection is considered down. The outage start time is taken from the first failed check.
- When the outage is confirmed, a single `DOWN` line is written. When a check succeeds again, an `UP` line and the total downtime are written.
- If the Pi itself loses its Wi-Fi connection during an outage (`wlan0` is not up), a `WIFI-DISCONNECTED` line is written, and `WIFI-RECONNECTED` when it comes back. Outages with these lines may be a problem with the Pi rather than the internet.
- Logs go to `~/outages/outages-YYYY-MM.txt`, with a new file each month. An outage that runs past the end of a month continues in the new month's file with a `CONTINUED` line. Timestamps are in local Alberta,Canada time (`America/Edmonton`).

### Example log

```
status  timestamp
START 2026-10-09T21:38:22-06:00
DOWN 2026-10-09T21:38:31-06:00
UP 2026-10-09T21:39:44-06:00
---Total downtime = 1m22s ---
```

Outages of an hour or more show hours too, for example `2h5m0s`.

## Requirements

- Raspberry Pi with both Wi-Fi and ethernet connected (tested on a Pi 4 running Raspberry Pi OS)
- JDK (`sudo apt install default-jdk`)
- Linux: the ping flags used are Linux-specific, so the program does not work on Windows

## Installation

### 1. Build

Copy `Main.java` to the Pi, then compile and package it:

```
javac Main.java
jar cfe wifimonitor.jar Main *.class
sudo mkdir -p /opt/wifimonitor
sudo mv wifimonitor.jar /opt/wifimonitor/
```

### 2. Create the `wifimonitor` command

Create `/usr/local/bin/wifimonitor` containing:

```
#!/bin/sh
exec java -jar /opt/wifimonitor/wifimonitor.jar "$@"
```

Make it executable:

```
sudo chmod +x /usr/local/bin/wifimonitor
```

### 3. Create the log folder

```
mkdir ~/outages
```

The program also creates this folder itself if it is missing.

### 4. Network setup

**ARP settings.** With ethernet and Wi-Fi on the same subnet, ping replies can come back over the wrong interface and be counted as failures. Create `/etc/sysctl.d/99-arp.conf`:

```
net.ipv4.conf.all.arp_ignore = 1
net.ipv4.conf.all.arp_announce = 2
```

Apply with `sudo sysctl --system`.

**Route priority.** Run `ip route` and confirm the `eth0` default route has a lower metric than `wlan0`, so everything except the monitor's pings uses ethernet.

**Wi-Fi power saving.** Turn it off so the radio doesn't doze and cause false outages:

```
nmcli connection show
sudo nmcli connection modify "<wifi connection>" 802-11-wireless.powersave 2
sudo nmcli connection up "<wifi connection>"
```

Verify with `iw dev wlan0 get power_save`.

**Fixed IPs.** Reserve both of the Pi's addresses (ethernet and Wi-Fi) in the router's DHCP settings.

### 5. Test

SSH into the Pi using its ethernet IP, run `wifimonitor`, and in a second session turn Wi-Fi off for about 40 seconds:

```
nmcli radio wifi off
nmcli radio wifi on
```

Stop the program with Ctrl+C and check that the log shows START, DOWN, WIFI-DISCONNECTED, WIFI-RECONNECTED, UP, and the total downtime.

### 6. Run as a service

Create `/etc/systemd/system/wifimonitor.service`:

```
[Unit]
Description=Wi-Fi downtime monitor
Wants=network-online.target
After=network-online.target

[Service]
ExecStart=/usr/local/bin/wifimonitor
User=admin
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
```

Replace `admin` with your username, then enable and start it:

```
sudo systemctl daemon-reload
sudo systemctl enable --now wifimonitor
```

### 7. Install the Wi-Fi watchdog

If the router rejects the Pi several times in a row, NetworkManager can mark the Wi-Fi connection as failed and stop reconnecting until someone runs `nmcli connection up` by hand. The monitor would then log one `WIFI-DISCONNECTED` outage that lasts for days. The watchdog in `watchdog/` checks `wlan0` every 2 minutes and, if it has been disconnected for at least 30 seconds, brings the Wi-Fi connection back up. It runs as root because a normal user is not allowed to control networking.

First, in `watchdog/wifi-watchdog.service`, replace `YOUR_WIFI_CONNECTION` with your Wi-Fi connection's name from `nmcli connection show`. To keep your filled-in copy out of git, save it as `wifi-watchdog.local.service` instead (files named `*.local.*` are ignored) and install that file as `wifi-watchdog.service`.

Copy the `watchdog` folder to the Pi, then from inside it:

```
sudo install -m 755 wifi-watchdog.sh /usr/local/bin/wifi-watchdog
sudo install -m 644 wifi-watchdog.service wifi-watchdog.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now wifi-watchdog.timer
```

Check it with `systemctl list-timers wifi-watchdog.timer`. To test it, run `sudo nmcli connection down "<wifi connection>"`: within about 2½ minutes the watchdog should bring it back, and `journalctl -u wifi-watchdog` should show the reconnect.

The watchdog leaves Wi-Fi alone when the radio is turned off (`nmcli radio wifi off`), so the test in step 5 still works.

## Usage

| Task | Command |
|---|---|
| Check status | `systemctl status wifimonitor` |
| View errors | `journalctl -u wifimonitor` |
| Read the log | `cat ~/outages/outages-YYYY-MM.txt` |
| See watchdog reconnects | `journalctl -u wifi-watchdog` |
| Print the outage report | `wifireport` |
| Stop | `sudo systemctl stop wifimonitor` |
| Apply a code update | Rebuild the jar, copy it to `/opt/wifimonitor/`, then `sudo systemctl restart wifimonitor` |

Don't run `wifimonitor` manually while the service is running; two copies would write to the same log.

## Analyzing the logs

`Analyze.java` reads every `outages-YYYY-MM.txt` file and prints a report: outage count, total, average, median and longest downtime, uptime percentage, a breakdown by month, hour of day, day of week and date, and the five longest outages. Outages where the Pi itself lost Wi-Fi (`WIFI-DISCONNECTED` or `NOTE` lines) are listed separately and left out of the statistics.

The report always reads all of the logs, so it stays correct when older log lines are edited (for example a hand-added `NOTE`).

### Install the `wifireport` command

Compile the report once, the same way as the monitor. (`java Analyze.java` also works, but it recompiles the code on every run, which takes about 4 seconds on a Pi 4. The compiled version takes under a second.)

Copy `Analyze.java` to the Pi, then compile and package it:

```
javac Analyze.java
jar cfe wifireport.jar Analyze Analyze*.class
sudo mkdir -p /opt/wifimonitor
sudo mv wifireport.jar /opt/wifimonitor/
```

`Analyze*.class` matters: the compiler writes a second class file, `Analyze$Outage.class`, which must be in the jar too.

Create `/usr/local/bin/wifireport` containing:

```
#!/bin/sh
exec java -XX:TieredStopAtLevel=1 -jar /opt/wifimonitor/wifireport.jar "$@"
```

(`-XX:TieredStopAtLevel=1` makes Java start faster for short programs like this one.) Make it executable:

```
sudo chmod +x /usr/local/bin/wifireport
```

### Run it

| Command | Report covers |
|---|---|
| `wifireport` (or `wifireport --all`) | all time |
| `wifireport --last 14` | the last 14 days, including today |
| `wifireport --last 30` | the last 30 days, including today |
| `wifireport --from 2026-11-01 --to 2026-11-30` | a custom window, both dates included |
| `wifireport --from 2026-11-01` | from a date up to today |
| `wifireport --help` | list the options |

`--last` takes any number of days. Dates are `YYYY-MM-DD` in local time (`America/Edmonton`). For a window, outages that cross its start or end count only the part inside it, and uptime is worked out over the window itself (from the first day in the logs, if the window starts earlier, up to now).

It reads `~/outages` by default. To read another folder, for example log files copied to another computer, pass it as an argument: `wifireport path/to/outages` (it can be combined with the options above). After changing `Analyze.java`, rebuild the jar and copy it to `/opt/wifimonitor/` again.

## Notes and limitations

- **Minimum outage length:** because of the 4-failure threshold, outages shorter than roughly 10–15 seconds are not recorded.
- **Clock after reboot:** the Pi has no battery-backed clock. If it reboots while the internet is down, timestamps may be wrong until it can sync again.
- **Startup:** if Wi-Fi takes a while to connect after boot, a short outage may be logged right after a reboot.
- **Time zone:** `America/Edmonton` is set in the code; change it there for other locations.
