# Copyright (C) 2026 YorokobiMaster
# SPDX-License-Identifier: Apache-2.0

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    $(HARDWARE_PATH)/sepolicy/system_ext/private \
    $(HARDWARE_PATH)/storage/sepolicy/system_ext/private

include $(HARDWARE_PATH)/packages/DashLedService/BoardConfig.mk
