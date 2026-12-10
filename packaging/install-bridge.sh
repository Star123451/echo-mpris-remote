#!/bin/sh
# Run as the desktop user from a logged-in Linux session.
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
binary=${1:-"$here/echo-mpris-bridge"}
if [ ! -r "$binary" ] || [ ! -r "$here/echo-mpris-bridge.service" ]; then
    printf '%s\n' 'Extract the Linux bridge release, or pass the path to a locally built bridge binary.' >&2
    exit 1
fi
if [ "$(id -u)" = 0 ]; then
    printf '%s\n' 'Run this installer as your desktop user, not with sudo.' >&2
    exit 1
fi
install -D -m 755 "$binary" "$HOME/.local/bin/echo-mpris-bridge"
install -D -m 644 "$here/echo-mpris-bridge.service" "$HOME/.config/systemd/user/echo-mpris-bridge.service"
systemctl --user daemon-reload
systemctl --user enable --now echo-mpris-bridge.service
systemctl --user restart echo-mpris-bridge.service
systemctl --user is-active echo-mpris-bridge.service
