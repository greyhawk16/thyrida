LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := wipe
LOCAL_SRC_FILES := wipe.c guard.c
LOCAL_LDLIBS := -ldl
LOCAL_CFLAGS := -std=c11 -O2 -Wall -Wextra -Werror
include $(BUILD_SHARED_LIBRARY)
