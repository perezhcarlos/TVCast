#!/bin/zsh
# Re-enable the apps that were disabled on the projector on 2026-12-30.
IP=${1:-192.168.1.28}
adb connect $IP:5555
for p in com.zeasn.deviceportal.asdprovider.xym_hisi351 com.tongji.cesu com.qiyivideo.sibichi; do
  adb -s $IP:5555 shell pm enable $p
done

# An app store that kept a processor core busy; turned off on 2027-01-02.
adb -s $IP:5555 shell pm enable com.dbappstore.lite

# Optional: restore the original HiRMS keep-alive list (removes the "airplay" entry added 2026-12-30).
# Backup: Projector/backup/backend_whitelist_apps.xml.orig
# adb -s $IP:5555 shell 'mount -o remount,rw /vendor && cp -p /data/local/tmp/backend_whitelist_apps.xml.orig /vendor/etc/backend_whitelist_apps.xml && mount -o remount,ro /vendor' && adb -s $IP:5555 reboot
