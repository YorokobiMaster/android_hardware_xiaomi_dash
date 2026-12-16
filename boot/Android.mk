# Copyright (C) 2026 YorokobiMaster
# SPDX-License-Identifier: Apache-2.0

ifeq ($(TARGET_DEVICE),dash)

first_stage_fstab := $(TARGET_VENDOR_RAMDISK_OUT)/first_stage_ramdisk/fstab.mt6991
fstab_filter := $(KERNEL_WORKSPACE)/kernel_device_modules-6.6/kernel/boot-compat/fstab-no-avb.awk

$(first_stage_fstab): PRIVATE_FSTAB_FILTER := $(fstab_filter)
$(first_stage_fstab): $(BOOT_PREBUILT_PATH)/fstab.mt6991 $(fstab_filter)
	$(hide) mkdir -p $(dir $@)
	$(hide) set -o pipefail; \
	    awk -f $(PRIVATE_FSTAB_FILTER) $< | \
	    awk '$$1 == "/dev/block/by-name/vbmeta" { $$5 = "first_stage_mount,nofail,slotselect" } { print }' > $@
ALL_DEFAULT_INSTALLED_MODULES += $(first_stage_fstab)

# mkbootfs reads the executable's mode from the generated system table.
$(call intermediates-dir-for,PACKAGING,vendor_boot)/vendor_ramdisk.cpio.lz4: $(TARGET_OUT)/etc/fs_config_files

ifdef BUILDING_VBMETA_IMAGE
$(PRODUCT_OUT)/vbmeta.img: $(BOOT_PREBUILT_PATH)/vbmeta_vendor.img
endif

endif
