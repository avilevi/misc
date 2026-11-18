#!/data/data/com.termux/files/usr/bin/sh
# Termux:Boot script — installed by scripts/install-termux-boot-sshd.sh into
# ~/.termux/boot/. Termux's sshd does not otherwise survive a reboot, which is
# the single most common reason the watch-manager's phone route is down.
#
# Termux:Boot must be installed once from F-Droid, and Termux must be opened
# once after boot for its boot scripts to run.
#
# Uncomment the wake lock if sshd stalls while the phone sleeps; it is a
# partial wakelock and shows Termux's persistent notification.
# termux-wake-lock
exec sshd
