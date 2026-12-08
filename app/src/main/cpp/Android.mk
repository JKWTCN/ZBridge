LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := zbridge_bird
LOCAL_SRC_FILES := bird_jni.c
LOCAL_CFLAGS := -std=c11 -O3 -Wall -Wextra
LOCAL_C_INCLUDES := $(BIRD_WEIGHTS_DIR)
include $(BUILD_SHARED_LIBRARY)
