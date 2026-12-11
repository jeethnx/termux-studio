LOCAL_PATH:= $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := libtermux-bootstrap
LOCAL_SRC_FILES := termux-bootstrap-zip.S termux-bootstrap.c
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := librish
LOCAL_SRC_FILES := studio-rish.c
LOCAL_CFLAGS := -fPIE
LOCAL_LDFLAGS := -fPIE -pie -Wl,-z,max-page-size=16384
include $(BUILD_EXECUTABLE)

# AGP invokes ndk-build with the module name ('rish'); also emit librish.so into NDK_APP_DST_DIR
# so Android PackageManager extracts the PIE executable with +x into nativeLibraryDir.
$(NDK_APP_DST_DIR)/librish.so: $(LOCAL_INSTALLED)
	$(call host-install,$<,$@)

$(LOCAL_MODULE): $(NDK_APP_DST_DIR)/librish.so
