#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# one-time watch setup over adb for builds WITHOUT the ROM bits (PetalWatch adb-installed = no privileged perms).
# a ROM build with wear-compat.mk doesn't need any of this, the Watch app does it itself.
# usage: phone-setup.sh SERIAL          set up
#        phone-setup.sh SERIAL --undo   delete the watch profile (all watch apps + data)
set -euo pipefail
s=${1:?serial}
if [[ ${2:-} == --undo ]]; then
    u=$(adb -s "$s" shell pm list users | sed -n 's/.*UserInfo{\([0-9]*\):Watch:.*/\1/p')
    [[ -n $u ]] && adb -s "$s" shell pm remove-user "$u"
    exit 0
fi
u=$(adb -s "$s" shell pm list users | sed -n 's/.*UserInfo{\([0-9]*\):Watch:.*/\1/p')
if [[ -z $u ]]; then
    u=$(adb -s "$s" shell pm create-user --profileOf 0 --managed Watch | sed -n 's/.*user id \([0-9]*\).*/\1/p')
fi
adb -s "$s" shell "am start-user $u >/dev/null
for p in com.google.android.gms com.android.vending com.google.android.gsf org.petalos.wearcompat.launcher; do pm install-existing --user $u \$p >/dev/null; done
for x in 0 $u; do for p in com.google.android.gms org.petalos.wearcompat.launcher; do
  pm grant --user \$x \$p android.permission.INTERACT_ACROSS_USERS; pm grant --user \$x \$p android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true; done; done
appops set --user $u org.petalos.wearcompat.launcher REQUEST_INSTALL_PACKAGES allow
settings --user $u put secure petal_wear_role watch
# shell-made profiles never get marked set up, and ATM refuses to show their activities (install prompt!)
settings --user $u put secure user_setup_complete 1
am force-stop --user $u com.google.android.gms; am force-stop --user 0 com.google.android.gms"
echo "watch profile = user $u; open Watch to finish"
