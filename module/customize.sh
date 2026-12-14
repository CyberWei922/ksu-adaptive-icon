#!/system/bin/sh
# KernelSU / Magisk module installer for KSU Adaptive Icon Fix

DATA_DIR="/data/adb/ksu_adaptive_icon"
CONFIG_FILE="$DATA_DIR/config.json"

ui_print "- Installing KSU Adaptive Icon Fix..."

if [ "$ARCH" != "arm64" ]; then
  abort "! Only arm64-v8a devices are currently supported (detected: $ARCH)"
fi

mkdir -p "$DATA_DIR"

if [ ! -f "$CONFIG_FILE" ]; then
  ui_print "- Creating default config.json"
  cat > "$CONFIG_FILE" <<'EOF'
{
  "version": 1,
  "enabled": true,
  "enableFullBleed": true,
  "enableWhitePlate": true,
  "enableFakeAdaptiveFix": true,
  "enableAdaptiveBg": true,
  "defaultFullBleedScale": 1.0,
  "defaultWhitePlateScale": 1.0,
  "extraScopes": [],
  "overrides": {}
}
EOF
else
  ui_print "- Preserving existing config.json"
fi

# Mark first-boot launcher icon cache cleanup so stale white-bordered icons refresh automatically
touch "$DATA_DIR/.need_cache_clear"

# Set permissions
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/bin/refresh_icons.sh" 0 0 0755

# Refresh scope & clear stale icon caches immediately (without touching desktop layouts)
ui_print "- Discovering installed launchers & clearing stale icon caches..."
sh "$MODPATH/bin/refresh_icons.sh" --refresh-scope >/dev/null 2>&1 || true
sh "$MODPATH/bin/refresh_icons.sh" --clear-only >/dev/null 2>&1 || true

ui_print "- Done! Reboot to activate Zygisk hook; open KSU WebUI anytime to inspect/tune."
