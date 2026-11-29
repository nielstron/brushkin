#include <android/bitmap.h>
#include <babl/babl.h>
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <vector>

// The decoded Android bitmap already contains premultiplied RGBA samples in the file's RGB space.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nielstron_brushkin_export_NativeDecode_applyRgbProfile(JNIEnv* env, jobject,
                                                                      jbyteArray profile, jobject bitmap) {
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    // The application initializes babl through GEGL. Standalone importer clients need it too.
    static const bool initialized = [] { babl_init(); return true; }();
    (void)initialized;
    jbyte* bytes = env->GetByteArrayElements(profile, nullptr);
    if (!bytes) return JNI_FALSE;
    const char* error = nullptr;
    const Babl* space = babl_space_from_icc(reinterpret_cast<const char*>(bytes),
        env->GetArrayLength(profile), BABL_ICC_INTENT_RELATIVE_COLORIMETRIC, &error);
    env->ReleaseByteArrayElements(profile, bytes, JNI_ABORT);
    if (!space) return JNI_FALSE;

    const char* encoding = "R'aG'aB'aA u8";
    const Babl* transform = babl_fish(babl_format_with_space(encoding, space), babl_format(encoding));
    if (!transform) return JNI_FALSE;
    std::vector<uint8_t> row(info.width * 4);
    void* address = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &address) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    uint8_t* pixels = static_cast<uint8_t*>(address);
    for (uint32_t y = 0; y < info.height; ++y, pixels += info.stride) {
        babl_process(transform, pixels, row.data(), info.width);
        std::memcpy(pixels, row.data(), row.size());
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}
