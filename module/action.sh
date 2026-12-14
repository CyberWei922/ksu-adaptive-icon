#!/system/bin/sh
# KernelSU Action button: quick clear icon caches & restart launcher
MODDIR="${0%/*}"
echo "Refreshing launcher scope, clearing icon caches, and restarting launcher..."
sh "$MODDIR/bin/refresh_icons.sh" --clear-and-restart
echo "Done!"
