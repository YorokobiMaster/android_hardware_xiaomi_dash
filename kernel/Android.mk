# Copyright (C) 2026 YorokobiMaster
# SPDX-License-Identifier: Apache-2.0

LOCAL_PATH := $(call my-dir)
ifeq ($(TARGET_DEVICE),dash)

.PHONY: kernel
kernel: $(PRODUCT_OUT)/kernel

# Native module installers export staging rules through installs.mk, not AndroidMk entries.
# Include their primary files so Make also includes the attached module ZIP contents.
ALL_DEFAULT_INSTALLED_MODULES += \
    $(TARGET_VENDOR_RAMDISK_OUT)/lib/modules/modules.load \
    $(TARGET_OUT_VENDOR_DLKM)/lib/modules/modules.load \
    $(TARGET_OUT_SYSTEM_DLKM)/lib/modules/modules.load

endif
