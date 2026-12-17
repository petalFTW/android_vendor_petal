# Copyright (C) 2026 petalOS; SPDX-License-Identifier: Apache-2.0
# Keep the complete AOSP backend alongside the PetalSettings front end.
PRODUCT_PACKAGES += \
    Settings \
    PetalSettings

# PetalDrop benched 2026-11-14 till we pick an AWDL radio. still adb-installable via its tools/build-local.py
# $(call inherit-product, vendor/petal/apps/PetalDrop/petaldrop.mk)
