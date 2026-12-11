#!/bin/sh
# Reconnects the Pi's Wi-Fi when NetworkManager has given up on it.
#
# After repeated failed attempts (for example the router rejecting the Pi for a minute),
# NetworkManager can mark the Wi-Fi connection as failed and stop reconnecting on its own
# until someone runs `nmcli connection up` by hand. This script does that for you.
# It is run as root by wifi-watchdog.timer; output goes to the journal.
#
# Settings (optional, as environment variables):
#   IFACE            Wi-Fi interface (default wlan0)
#   WIFI_CONNECTION  NetworkManager connection name (default: the first Wi-Fi connection)

IFACE="${IFACE:-wlan0}"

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

# nmcli -t escapes ':' in names as '\:'.
CONN="${WIFI_CONNECTION:-$(nmcli -t -f NAME,TYPE connection show \
    | sed -n 's/:802-11-wireless$//p' | sed 's/\\:/:/g' | head -n 1)}"

if [ -z "$CONN" ]; then
    echo "$IFACE is disconnected, but no Wi-Fi connection was found to bring up"
    exit 1
fi

echo "$IFACE is disconnected; bringing up \"$CONN\""
if nmcli -w 60 connection up "$CONN"; then
    echo "Reconnected \"$CONN\""
else
    echo "Reconnect failed; will try again on the next run"
    exit 1
fi
