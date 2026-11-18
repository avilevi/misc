#!/usr/bin/env bash
# Install the Termux:Boot hook that starts sshd at boot.
#
#   ./scripts/install-termux-boot-sshd.sh
#   PHONE=u0_a412@100.74.154.110 PORT=8022 ./scripts/install-termux-boot-sshd.sh
#
# Termux's sshd does not survive a reboot, and the watch-manager's phone route
# needs it. This is a one-time fix; after it, the phone route is available
# without touching Termux. It needs Termux:Boot installed on the phone (from
# F-Droid) and Termux opened once after boot.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PHONE="${PHONE:-u0_a412@100.74.154.110}"
PORT="${PORT:-8022}"

if ! timeout 6 bash -c "cat < /dev/null > /dev/tcp/${PHONE#*@}/${PORT}" 2>/dev/null; then
    echo "!! ${PHONE#*@}:${PORT} is not answering. Open Termux on the phone and run 'sshd' first." >&2
    exit 1
fi

ssh -p "$PORT" "$PHONE" 'mkdir -p ~/.termux/boot'
scp -P "$PORT" "$HERE/termux-boot-sshd.sh" "$PHONE:~/.termux/boot/10-sshd"
ssh -p "$PORT" "$PHONE" 'chmod +x ~/.termux/boot/10-sshd && ls -l ~/.termux/boot/10-sshd'
echo
echo "installed. If Termux:Boot is not on the phone, install it from F-Droid;"
echo "otherwise sshd will start on the next boot. Check with:"
echo "  ssh -p $PORT $PHONE 'pgrep -f sshd | head'"
