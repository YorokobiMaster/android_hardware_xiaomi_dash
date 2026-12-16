# Copyright (C) 2026 YorokobiMaster
# SPDX-License-Identifier: Apache-2.0

PRODUCT_SOONG_NAMESPACES += $(HARDWARE_PATH)

$(call inherit-product, $(HARDWARE_PATH)/storage/device.mk)

# Audio
PRODUCT_PACKAGES += \
    dash-audio-parameter-parser \
    libaudiopolicymanagercustom

PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.audio.ihaladaptervendorextension_enabled=true

# Device apps
PRODUCT_PACKAGES += \
    DashCharging \
    DashDolby \
    PowerOffAlarm

$(call inherit-product, $(HARDWARE_PATH)/packages/DashLedService/led.mk)
$(call inherit-product, $(HARDWARE_PATH)/packages/DashWake/wake.mk)

# Runtime configuration
PRODUCT_PACKAGES += \
    init.off-mode-charge.rc \
    privapp-permissions-dash-hardware
