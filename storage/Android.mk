# Copyright (C) 2026 YorokobiMaster
# SPDX-License-Identifier: Apache-2.0

LOCAL_PATH := $(call my-dir)

ifeq ($(TARGET_DEVICE),dash)
include $(CLEAR_VARS)
LOCAL_MODULE := fstab.dash
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_PATH := $(TARGET_ROOT_OUT)

storage_fstab_generator := $(LOCAL_PATH)/add-storage-wear.py
LOCAL_PREBUILT_MODULE_FILE := $(call intermediates-dir-for,ETC,$(LOCAL_MODULE))/fstab
$(LOCAL_PREBUILT_MODULE_FILE): PRIVATE_GENERATOR := $(storage_fstab_generator)
$(LOCAL_PREBUILT_MODULE_FILE): $(BOOT_PREBUILT_PATH)/fstab.mt6991 $(storage_fstab_generator)
	$(hide) mkdir -p $(dir $@)
	$(hide) python3 $(PRIVATE_GENERATOR) $< $@

include $(BUILD_PREBUILT)
endif
