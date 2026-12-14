#!/system/bin/sh
MODDIR="${0%/*}"
DATA_DIR="/data/adb/ksu_adaptive_icon"

# Wait for Android package manager & boot completion
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done
sleep 3

# 1. Refresh dynamic scope list (all installed HOME launchers + SystemUI + Settings)
sh "$MODDIR/bin/refresh_icons.sh" --refresh-scope >/dev/null 2>&1 || true

# 2. On first boot after install/update, clear stale launcher icon caches once and restart launcher
if [ -f "$DATA_DIR/.need_cache_clear" ]; then
  rm -f "$DATA_DIR/.need_cache_clear"
  sh "$MODDIR/bin/refresh_icons.sh" --clear-and-restart >/dev/null 2>&1 || true
fi
