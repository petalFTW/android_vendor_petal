# SPDX-License-Identifier: Apache-2.0
# petal phone+watch 2-in-1. pulled in from the device mk.
# microG side lives in the petal microG build (wearable core), ship that too or the watch has nobody to talk to

PRODUCT_PACKAGES += \
    PetalWatch \
    PetalWatchProfileOverlay \
    petal-wear-compat
