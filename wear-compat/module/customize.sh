# SPDX-License-Identifier: Apache-2.0
[ "$KSU" = true ] || abort "Install with KernelSU Manager."
[ "${KSU_LATE_LOAD:-0}" != 1 ] || abort "Boot-time KernelSU is required; Package Manager reads the library at boot."
[ "$API" -ge 35 ] && [ "$API" -le 36 ] || abort "This preview targets phone Android 15 and 16."
if /system/bin/pm list libraries | /system/bin/grep -qx 'library:com.google.android.wearable'; then
    # Allow upgrades only when Package Manager resolves our path (not just our file existing).
    /system/bin/dumpsys package libraries | /system/bin/grep -F 'com.google.android.wearable' | \
        /system/bin/grep -qF '/system/framework/petal-wear-compat.jar' || \
        abort "The device already publishes a different Wear shared library."
fi
ui_print "A boot-time mounting metamodule is required. Reboot and confirm Package Manager sees the library."
