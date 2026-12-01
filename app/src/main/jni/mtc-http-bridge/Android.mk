LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := mtc-http-bridge
LOCAL_SRC_FILES := mtc_http_bridge.c
LOCAL_CFLAGS := -O3 -Wall -Wextra -Wno-unused-parameter
LOCAL_LDLIBS := -llog
include $(BUILD_SHARED_LIBRARY)
