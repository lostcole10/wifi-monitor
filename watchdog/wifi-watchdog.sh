#!/bin/sh
# Reconnects the Pi's Wi-Fi when NetworkManager has given up on it.
#
# After repeated failed attempts (for example the router rejecting the Pi for a minute),
# NetworkManager can mark the Wi-Fi connection as failed and stop reconnecting on its own
# until someone runs `nmcli connection up` by hand. This script does that for you.
# It is run as root by wifi-watchdog.timer; output goes to the journal.
#
# Settings (environment variables, set in wifi-watchdog.service):
#   WIFI_CONNECTION  NetworkManager connection name (required)
#   IFACE            Wi-Fi interface (default wlan0)

IFACE="${IFACE:-wlan0}"
CONN="$WIFI_CONNECTION"

if [ -z "$CONN" ] || [ "$CONN" = "YOUR_WIFI_CONNECTION" ]; then
    echo "WIFI_CONNECTION is not set: put your Wi-Fi connection name in wifi-watchdog.service"
    exit 1
fi

# NetworkManager device state number: 30 = disconnected, 100 = connected, 120 = failed.
# Other states (connecting, unavailable because the radio is off, ...) are left alone.
needs_reconnect() {
    state=$(nmcli -g GENERAL.STATE device show "$IFACE" 2>/dev/null | cut -d' ' -f1)
    [ "$state" = "30" ] || [ "$state" = "120" ]
}

needs_reconnect || exit 0

# NetworkManager may be between its own retries; give it a chance before stepping in.
sleep 30
needs_reconnect || exit 0

echo "$IFACE is disconnected; bringing up \"$CONN\""
if nmcli -w 60 connection up "$CONN"; then
    echo "Reconnected \"$CONN\""
else
    echo "Reconnect failed; will try again on the next run"
    exit 1
fi
