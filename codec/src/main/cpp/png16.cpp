#include <android/bitmap.h>
#include <jni.h>
#include <png.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>

namespace {

// Decode PNG variants for which Android quantizes samples or applies alpha before color conversion.
// Read a row at a time and write display-ready pixels directly into the bounded Android bitmap.
struct PngReader {
  JNIEnv *env;
  jbyteArray input;
  jbyte *bytes;
  size_t remaining;
  size_t offset = 0;
  png_structp png = nullptr;
  png_infop info = nullptr;
  uint8_t *row = nullptr;
  jobject bitmap = nullptr;
  void *pixels = nullptr;

  ~PngReader() {
    if (pixels) AndroidBitmap_unlockPixels(env, bitmap);
    std::free(row);
    if (png) png_destroy_read_struct(&png, &info, nullptr);
    if (bytes) env->ReleaseByteArrayElements(input, bytes, JNI_ABORT);
  }
};

static void readBytes(png_structp png, png_bytep out, png_size_t count) {
  auto &reader = *static_cast<PngReader *>(png_get_io_ptr(png));
  if (count > reader.remaining) png_error(png, "Incomplete PNG");
  std::memcpy(out, reader.bytes + reader.offset, count);
  reader.offset += count;
  reader.remaining -= count;
}

// Invert the sRGB transfer function at the 255 rounding boundaries. This maps all
// 65,536 input codes with 255 exponentiations, regardless of the image dimensions.
static void makeSrgbLut(std::array<uint8_t, 65536> &lut, double fileGamma) {
  size_t begin = 0;
  for (int code = 0; code < 255; ++code) {
    const double srgb = (code + 0.5) / 255.0;
    const double linear = srgb <= 0.04045 ? srgb / 12.92 : std::pow((srgb + 0.055) / 1.055, 2.4);
    const double scaled = std::pow(linear, fileGamma) * 65535.0;
    const size_t rawEnd = !(scaled > 0.0) ? 0 : (scaled >= 65536.0 ? lut.size() : static_cast<size_t>(std::ceil(scaled)));
    const size_t end = std::clamp(rawEnd, begin, lut.size());
    std::fill(lut.begin() + begin, lut.begin() + end, static_cast<uint8_t>(code));
    begin = end;
  }
  std::fill(lut.begin() + begin, lut.end(), uint8_t{255});
}

static uint32_t sampleCenter(uint32_t index, uint32_t source, uint32_t target) {
  return ((2ULL * index + 1) * source) / (2ULL * target);
}

// Allocate after checking the palette and color profile so ordinary indexed PNGs
// can use Android's decoder without allocating an unused image-sized bitmap.
static jobject createBitmap(JNIEnv *env, jint width, jint height) {
  jclass config = env->FindClass("android/graphics/Bitmap$Config");
  jfieldID argb = env->GetStaticFieldID(config, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
  jclass bitmap = env->FindClass("android/graphics/Bitmap");
  jmethodID create = env->GetStaticMethodID(bitmap, "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
  return env->CallStaticObjectMethod(bitmap, create, width, height, env->GetStaticObjectField(config, argb));
}

static uint8_t associate(uint8_t channel, unsigned alpha) {
  return static_cast<uint8_t>((channel * alpha + 127) / 255);
}

static bool decodeColorPng(PngReader &reader, jint targetWidth, jint targetHeight) {
  png_structp png = reader.png;
  if (setjmp(png_jmpbuf(png))) {
    if (reader.pixels) {
      AndroidBitmap_unlockPixels(reader.env, reader.bitmap);
      reader.pixels = nullptr;
    }
    reader.env->ThrowNew(reader.env->FindClass("java/lang/IllegalArgumentException"), "Unable to read PNG pixels");
    return false;
  }
  png_set_read_fn(png, &reader, readBytes);
  png_read_info(png, reader.info);
  const unsigned colorType = png_get_color_type(png, reader.info);
  const bool indexed = colorType == PNG_COLOR_TYPE_PALETTE;
  if (!indexed && (png_get_bit_depth(png, reader.info) != 16 ||
      (colorType != PNG_COLOR_TYPE_GRAY && colorType != PNG_COLOR_TYPE_GRAY_ALPHA))) return false;

  // Leave embedded profiles, specified primaries and HDR transfer functions to Android's color management.
  if (png_get_valid(png, reader.info, PNG_INFO_iCCP | PNG_INFO_cICP | PNG_INFO_cHRM)) return false;
  double gamma = 0;
  const bool convertGamma = !png_get_valid(png, reader.info, PNG_INFO_sRGB) &&
                            png_get_gAMA(png, reader.info, &gamma) && gamma > 0;
  png_bytep alphaTable = nullptr;
  int alphaCount = 0;
  png_get_tRNS(png, reader.info, &alphaTable, &alphaCount, nullptr);
  if (indexed && (!convertGamma || !alphaTable || std::none_of(alphaTable, alphaTable + alphaCount,
      [](uint8_t a) { return a > 0 && a < 255; }))) return false;

  std::array<uint8_t, 65536> srgb;
  if (convertGamma) makeSrgbLut(srgb, gamma);
  else for (size_t i = 0; i < srgb.size(); ++i) srgb[i] = (i + 128) / 257;

  std::array<std::array<uint8_t, 4>, 256> colors;
  int colorCount = 0;
  if (indexed) {
    png_colorp palette = nullptr;
    if (!png_get_PLTE(png, reader.info, &palette, &colorCount)) png_error(png, "Missing PNG palette");
    for (int i = 0; i < colorCount; ++i) {
      const uint8_t a = i < alphaCount ? alphaTable[i] : 255;
      const auto &c = palette[i];
      colors[i] = {associate(srgb[c.red * 257], a), associate(srgb[c.green * 257], a),
                   associate(srgb[c.blue * 257], a), a};
    }
    png_set_packing(png);
  } else if (png_get_valid(png, reader.info, PNG_INFO_tRNS)) {
    png_set_tRNS_to_alpha(png);
  }
  const int passes = png_set_interlace_handling(png);
  png_read_update_info(png, reader.info);
  const uint32_t width = png_get_image_width(png, reader.info), height = png_get_image_height(png, reader.info);
  const int channels = png_get_channels(png, reader.info);
  reader.bitmap = createBitmap(reader.env, targetWidth, targetHeight);
  if (!reader.bitmap) return false;
  AndroidBitmapInfo target{};
  if (AndroidBitmap_getInfo(reader.env, reader.bitmap, &target) != ANDROID_BITMAP_RESULT_SUCCESS)
    png_error(png, "Unable to access PNG bitmap");
  reader.row = static_cast<uint8_t *>(std::malloc(png_get_rowbytes(png, reader.info)));
  if (!reader.row || AndroidBitmap_lockPixels(reader.env, reader.bitmap, &reader.pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
    png_error(png, "Unable to allocate PNG pixels");

  for (int pass = 0; pass < passes; ++pass) {
    uint32_t dy = 0;
    uint32_t sourceY = sampleCenter(0, height, target.height);
    for (uint32_t y = 0; y < height; ++y) {
      const bool selected = y == sourceY;
      const bool available = passes == 1 || PNG_ROW_IN_INTERLACE_PASS(y, pass);
      png_read_row(png, selected && available ? reader.row : nullptr, nullptr);
      if (!selected) continue;
      if (available) {
        auto dest = static_cast<uint8_t *>(reader.pixels) + static_cast<size_t>(dy) * target.stride;
        for (uint32_t x = 0; x < target.width; ++x) {
          const uint32_t sourceX = target.width == width ? x : sampleCenter(x, width, target.width);
          if (passes > 1 && !PNG_COL_IN_INTERLACE_PASS(sourceX, pass)) continue;
          uint8_t *pixel = dest + 4 * x;
          if (indexed) {
            const unsigned index = reader.row[sourceX];
            if (index >= static_cast<unsigned>(colorCount)) png_error(png, "Invalid PNG palette index");
            std::memcpy(pixel, colors[index].data(), 4);
          } else {
            const uint8_t *p = reader.row + static_cast<size_t>(sourceX) * channels * 2;
            const uint8_t level = srgb[(p[0] << 8) | p[1]];
            const unsigned alpha = channels == 2 ? (((p[2] << 8) | p[3]) + 128) / 257 : 255;
            pixel[0] = pixel[1] = pixel[2] = associate(level, alpha);
            pixel[3] = static_cast<uint8_t>(alpha);
          }
        }
      }
      if (++dy < target.height) sourceY = sampleCenter(dy, height, target.height);
    }
  }
  png_read_end(png, nullptr);
  return true;
}

} // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_nielstron_brushkin_codec_NativeDecode_colorPng(JNIEnv *env, jobject, jbyteArray input, jint width, jint height) {
  PngReader reader{env, input, env->GetByteArrayElements(input, nullptr), static_cast<size_t>(env->GetArrayLength(input))};
  if (!reader.bytes) return nullptr;
  reader.png = png_create_read_struct(PNG_LIBPNG_VER_STRING, nullptr, nullptr, nullptr);
  if (!reader.png || !(reader.info = png_create_info_struct(reader.png))) {
    env->ThrowNew(env->FindClass("java/lang/OutOfMemoryError"), "Unable to allocate PNG decoder");
    return nullptr;
  }
  return decodeColorPng(reader, width, height) ? reader.bitmap : nullptr;
}
