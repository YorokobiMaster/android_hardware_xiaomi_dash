# Copyright (C) 2026 YorokobiMaster
# SPDX-License-Identifier: Apache-2.0

PRODUCT_PACKAGES += \
    DashEsim \
    DashEsimGlobalOverlay \
    DashEsimIndiaOverlay \
    dash-esim-control \
    dash-esim-modem \
    init.dash-esim.rc

# Removable eUICCs do not require the POCO modem switch.
PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.hardware.telephony.euicc.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/permissions/android.hardware.telephony.euicc.xml \
    $(HARDWARE_PATH)/esim/config/privapp-permissions-dash-esim.xml:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/permissions/privapp-permissions-dash-esim.xml
