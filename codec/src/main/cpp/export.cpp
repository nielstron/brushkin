#include <algorithm>
#include <csetjmp>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <jni.h>
#include <jpeglib.h>
#include <png.h>
#include <string>
#include <vector>
#include <webp/encode.h>
#include <webp/mux.h>

static void fail(JNIEnv *env, const char *message) {
  env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), message);
}
static jbyteArray bytes(JNIEnv *env, const unsigned char *data, size_t n) {
  auto result = env->NewByteArray(n);
  if (result)
    env->SetByteArrayRegion(result, 0, n,
                            reinterpret_cast<const jbyte *>(data));
  return result;
}
static bool validPixels(JNIEnv *env, jintArray pixels, int w, int h) {
  if (!pixels || w <= 0 || h <= 0 ||
      static_cast<int64_t>(w) * h > env->GetArrayLength(pixels)) {
    fail(env, "Invalid image dimensions");
    return false;
  }
  return true;
}
static std::vector<unsigned char> rgba(JNIEnv *env, jintArray pixels, int w,
                                       int h, bool white = false) {
  if (!validPixels(env, pixels, w, h))
    return {};
  const size_t count = static_cast<size_t>(w) * h;
  std::vector<unsigned char> out(count * (white ? 3 : 4));
  constexpr size_t BAND = 1 << 16;
  std::vector<jint> band(std::min(count, BAND));
  for (size_t offset = 0; offset < count; offset += band.size()) {
    const size_t n = std::min(band.size(), count - offset);
    env->GetIntArrayRegion(pixels, static_cast<jsize>(offset),
                           static_cast<jsize>(n), band.data());
    if (white) {
      unsigned char *dst = out.data() + offset * 3;
      for (size_t i = 0; i < n; i++) {
        const uint32_t p = static_cast<uint32_t>(band[i]), a = p >> 24;
        const uint32_t r = (p >> 16) & 255u, g = (p >> 8) & 255u, b = p & 255u;
        if (a == 255u) {
          dst[i * 3] = r;
          dst[i * 3 + 1] = g;
          dst[i * 3 + 2] = b;
        } else {
          const uint32_t bg = 255u * (255u - a) + 127u;
          dst[i * 3] = (r * a + bg) / 255u;
          dst[i * 3 + 1] = (g * a + bg) / 255u;
          dst[i * 3 + 2] = (b * a + bg) / 255u;
        }
      }
    } else {
      unsigned char *dst = out.data() + offset * 4;
      for (size_t i = 0; i < n; i++) {
        const uint32_t p = static_cast<uint32_t>(band[i]);
        dst[i * 4] = (p >> 16) & 255u;
        dst[i * 4 + 1] = (p >> 8) & 255u;
        dst[i * 4 + 2] = p & 255u;
        dst[i * 4 + 3] = p >> 24;
      }
    }
  }
  return out;
}
struct JpegError {
  jpeg_error_mgr pub;
  jmp_buf jump;
  char message[JMSG_LENGTH_MAX];
};
static void jpegError(j_common_ptr c) {
  auto e = reinterpret_cast<JpegError *>(c->err);
  (*c->err->format_message)(c, e->message);
  longjmp(e->jump, 1);
}
struct QuantTables {
  bool present[NUM_QUANT_TBLS]{};
  unsigned int values[NUM_QUANT_TBLS][DCTSIZE2]{};
};
static bool readQuantTables(const unsigned char *encoded, size_t n,
                            QuantTables &tables, char *message) {
  jpeg_decompress_struct d{};
  JpegError error{};
  d.err = jpeg_std_error(&error.pub);
  error.pub.error_exit = jpegError;
  if (setjmp(error.jump)) {
    jpeg_destroy_decompress(&d);
    std::strncpy(message, error.message, JMSG_LENGTH_MAX);
    message[JMSG_LENGTH_MAX - 1] = '\0';
    return false;
  }
  jpeg_create_decompress(&d);
  jpeg_mem_src(&d, encoded, n);
  jpeg_read_header(&d, TRUE);
  for (int i = 0; i < NUM_QUANT_TBLS; i++)
    if (d.quant_tbl_ptrs[i]) {
      tables.present[i] = true;
      for (int j = 0; j < DCTSIZE2; j++)
        tables.values[i][j] = d.quant_tbl_ptrs[i]->quantval[j];
    }
  jpeg_destroy_decompress(&d);
  return true;
}
struct JpegBuffer {
  unsigned char *data = nullptr;
  unsigned long size = 0;
};
static bool encodeJpegBuffer(const unsigned char *data, int w, int h,
                             int quality, int smoothing, bool progressive,
                             bool arithmetic, bool optimize, int restart,
                             int sampling, int dct,
                             const QuantTables *tables, bool cmyk,
                             int resolution, JpegBuffer &out, char *message) {
  jpeg_compress_struct c{};
  JpegError error{};
  c.err = jpeg_std_error(&error.pub);
  error.pub.error_exit = jpegError;
  if (setjmp(error.jump)) {
    jpeg_destroy_compress(&c);
    std::strncpy(message, error.message, JMSG_LENGTH_MAX);
    message[JMSG_LENGTH_MAX - 1] = '\0';
    return false;
  }
  jpeg_create_compress(&c);
  jpeg_mem_dest(&c, &out.data, &out.size);
  c.image_width = w;
  c.image_height = h;
  c.input_components = cmyk ? 4 : 3;
  c.in_color_space = cmyk ? JCS_CMYK : JCS_RGB;
  jpeg_set_defaults(&c);
  c.density_unit = 1;
  c.X_density = resolution;
  c.Y_density = resolution;
  if (cmyk)
    c.write_Adobe_marker = TRUE;
  jpeg_set_quality(&c, quality, TRUE);
  if (tables) {
    for (int i = 0; i < NUM_QUANT_TBLS; i++)
      if (tables->present[i])
        jpeg_add_quant_table(&c, i, tables->values[i], 100, TRUE);
  }
  c.smoothing_factor = smoothing;
  c.optimize_coding = optimize;
  c.arith_code = arithmetic;
  c.restart_in_rows = restart;
  c.dct_method = dct == 1 ? JDCT_IFAST : dct == 2 ? JDCT_FLOAT : JDCT_ISLOW;
  if (!cmyk) {
    c.comp_info[0].h_samp_factor = (sampling == 1 || sampling == 3) ? 2 : 1;
    c.comp_info[0].v_samp_factor = (sampling == 2 || sampling == 3) ? 2 : 1;
  }
  if (progressive)
    jpeg_simple_progression(&c);
  jpeg_start_compress(&c, TRUE);
  const size_t stride = static_cast<size_t>(w) * (cmyk ? 4 : 3);
  while (c.next_scanline < c.image_height) {
    JSAMPROW row = const_cast<unsigned char *>(data) +
                   static_cast<size_t>(c.next_scanline) * stride;
    jpeg_write_scanlines(&c, &row, 1);
  }
  jpeg_finish_compress(&c);
  jpeg_destroy_compress(&c);
  return true;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_jpeg(
    JNIEnv *env, jobject, jintArray pixels, jint w, jint h, jint quality,
    jint smoothing, jboolean progressive, jboolean arithmetic,
    jboolean optimize, jint restart, jint sampling, jint dct,
    jbyteArray original, jboolean cmyk, jint resolution) {
  auto data = rgba(env, pixels, w, h, true);
  if (data.empty())
    return nullptr;
  const size_t count = static_cast<size_t>(w) * h;
  if (cmyk) {
    std::vector<unsigned char> separated(count * 4);
    for (size_t i = 0; i < count; i++) {
      unsigned int max = data[i * 3];
      if (data[i * 3 + 1] > max)
        max = data[i * 3 + 1];
      if (data[i * 3 + 2] > max)
        max = data[i * 3 + 2];
      for (int c = 0; c < 3; c++)
        separated[i * 4 + c] =
            max ? (data[i * 3 + c] * 255 + max / 2) / max : 255;
      separated[i * 4 + 3] = max;
    }
    data.swap(separated);
  }
  QuantTables tables{};
  const QuantTables *tablesPtr = nullptr;
  char message[JMSG_LENGTH_MAX] = "";
  if (original) { // Reuse original quantization tables, as GIMP's "original
                  // quality" option does.
    auto n = env->GetArrayLength(original);
    std::vector<unsigned char> encoded(n);
    env->GetByteArrayRegion(original, 0, n,
                            reinterpret_cast<jbyte *>(encoded.data()));
    if (!readQuantTables(encoded.data(), encoded.size(), tables, message)) {
      fail(env, message);
      return nullptr;
    }
    tablesPtr = &tables;
  }
  JpegBuffer out{};
  if (!encodeJpegBuffer(data.data(), w, h, quality, smoothing, progressive,
                        arithmetic, optimize, restart, sampling, dct,
                        tablesPtr, cmyk, resolution, out, message)) {
    free(out.data);
    fail(env, message);
    return nullptr;
  }
  auto result = bytes(env, out.data, out.size);
  free(out.data);
  return result;
}
static void pngWrite(png_structp png, png_bytep data, png_size_t n) {
  auto out = static_cast<std::vector<unsigned char> *>(png_get_io_ptr(png));
  out->insert(out->end(), data, data + n);
}
static bool writePng(std::vector<unsigned char> &out,
                     std::vector<png_bytep> &rows, int w, int h, int depth,
                     int type, int compression, bool interlace) {
  auto png =
      png_create_write_struct(PNG_LIBPNG_VER_STRING, nullptr, nullptr, nullptr);
  if (!png)
    return false;
  auto info = png_create_info_struct(png);
  if (!info) {
    png_destroy_write_struct(&png, nullptr);
    return false;
  }
  if (setjmp(png_jmpbuf(png))) {
    png_destroy_write_struct(&png, &info);
    return false;
  }
  png_set_write_fn(png, &out, pngWrite, nullptr);
  png_set_IHDR(png, info, w, h, depth, type,
               interlace ? PNG_INTERLACE_ADAM7 : PNG_INTERLACE_NONE,
               PNG_COMPRESSION_TYPE_DEFAULT, PNG_FILTER_TYPE_DEFAULT);
  png_set_compression_level(png, compression);
  png_write_info(png, info);
  png_write_image(png, rows.data());
  png_write_end(png, info);
  png_destroy_write_struct(&png, &info);
  return true;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_png(
    JNIEnv *env, jobject, jintArray pixels, jint w, jint h, jint format,
    jint compression, jboolean interlace) {
  if (!validPixels(env, pixels, w, h))
    return nullptr;
  bool gray = format >= 5, alpha = format == 0 || format == 2 || format == 4 ||
                                   format == 6 || format == 8;
  int depth =
      (format == 3 || format == 4 || format == 7 || format == 8) ? 16 : 8;
  int channels = (gray ? 1 : 3) + (alpha ? 1 : 0);
  const size_t count = static_cast<size_t>(w) * h;
  const size_t rowBytes = static_cast<size_t>(w) * channels * (depth / 8);
  std::vector<unsigned char> converted(count * channels * (depth / 8));
  constexpr size_t BAND = 1 << 16;
  std::vector<jint> band(std::min(count, BAND));
  size_t index = 0;
  for (size_t offset = 0; offset < count; offset += band.size()) {
    const size_t n = std::min(band.size(), count - offset);
    env->GetIntArrayRegion(pixels, static_cast<jsize>(offset),
                           static_cast<jsize>(n), band.data());
    for (size_t i = 0; i < n; i++) {
      const uint32_t px = static_cast<uint32_t>(band[i]);
      const uint32_t a = px >> 24;
      const uint32_t r = (px >> 16) & 255u, gr = (px >> 8) & 255u, b = px & 255u;
      const uint32_t g = gray ? (r * 299u + gr * 587u + b * 114u + 500u) / 1000u : 0u;
      const uint32_t comps[3] = {r, gr, b};
      for (int c = 0; c < channels; c++) {
        uint32_t value = (alpha && c == channels - 1) ? a : (gray ? g : comps[c]);
        if (!alpha && a != 255u)
          value = (value * a + 255u * (255u - a) + 127u) / 255u;
        converted[index++] = static_cast<unsigned char>(value);
        if (depth == 16)
          converted[index++] = static_cast<unsigned char>(value);
      }
    }
  }
  std::vector<png_bytep> rows(h);
  for (int y = 0; y < h; y++)
    rows[y] = converted.data() + static_cast<size_t>(y) * rowBytes;
  std::vector<unsigned char> out;
  int type = gray ? (alpha ? PNG_COLOR_TYPE_GRAY_ALPHA : PNG_COLOR_TYPE_GRAY)
                  : (alpha ? PNG_COLOR_TYPE_RGBA : PNG_COLOR_TYPE_RGB);
  if (!writePng(out, rows, w, h, depth, type, compression, interlace)) {
    fail(env, "PNG encoding failed");
    return nullptr;
  }
  return bytes(env, out.data(), out.size());
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_webp(
    JNIEnv *env, jobject, jintArray pixels, jint w, jint h, jboolean lossless,
    jint quality, jint alphaQuality, jint preset, jboolean sharp) {
  auto data = rgba(env, pixels, w, h);
  if (data.empty())
    return nullptr;
  WebPConfig config;
  WebPConfigPreset(&config, static_cast<WebPPreset>(preset), quality);
  config.lossless = lossless;
  config.alpha_quality = alphaQuality;
  config.use_sharp_yuv = sharp;
  config.exact = 1;
  WebPPicture pic;
  WebPPictureInit(&pic);
  pic.width = w;
  pic.height = h;
  pic.use_argb = 1;
  WebPMemoryWriter writer;
  WebPMemoryWriterInit(&writer);
  pic.writer = WebPMemoryWrite;
  pic.custom_ptr = &writer;
  if (!WebPPictureImportRGBA(&pic, data.data(), w * 4) ||
      !WebPEncode(&config, &pic)) {
    WebPPictureFree(&pic);
    WebPMemoryWriterClear(&writer);
    fail(env, "WebP encoding failed");
    return nullptr;
  }
  auto result = bytes(env, writer.mem, writer.size);
  WebPPictureFree(&pic);
  WebPMemoryWriterClear(&writer);
  return result;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_webpMetadata(
    JNIEnv *env, jobject, jbyteArray encoded, jbyteArray exif, jbyteArray xmp,
    jbyteArray profile) {
  auto n = env->GetArrayLength(encoded);
  std::vector<unsigned char> input(n);
  env->GetByteArrayRegion(encoded, 0, n,
                          reinterpret_cast<jbyte *>(input.data()));
  WebPData image{input.data(), input.size()};
  auto mux = WebPMuxCreate(&image, 1);
  if (!mux) {
    fail(env, "Invalid WebP image");
    return nullptr;
  }
  auto add = [&](const char *type, jbyteArray value) {
    if (!value)
      return;
    auto size = env->GetArrayLength(value);
    std::vector<unsigned char> data(size);
    env->GetByteArrayRegion(value, 0, size,
                            reinterpret_cast<jbyte *>(data.data()));
    WebPData chunk{data.data(), data.size()};
    WebPMuxSetChunk(mux, type, &chunk, 1);
  };
  add("EXIF", exif);
  add("XMP ", xmp);
  add("ICCP", profile);
  WebPData out;
  WebPDataInit(&out);
  auto status = WebPMuxAssemble(mux, &out);
  WebPMuxDelete(mux);
  if (status != WEBP_MUX_OK) {
    fail(env, "WebP metadata writing failed");
    return nullptr;
  }
  auto result = bytes(env, out.bytes, out.size);
  WebPDataClear(&out);
  return result;
}
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_animationStart(
    JNIEnv *env, jobject, jint w, jint h, jint loops, jboolean minimize,
    jint distance) {
  WebPAnimEncoderOptions options;
  WebPAnimEncoderOptionsInit(&options);
  options.anim_params.loop_count = loops;
  options.minimize_size = minimize;
  options.kmax = distance;
  options.kmin = distance / 2 + 1;
  auto encoder = WebPAnimEncoderNew(w, h, &options);
  if (!encoder)
    fail(env, "Could not start WebP animation");
  return reinterpret_cast<jlong>(encoder);
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_animationAdd(
    JNIEnv *env, jobject, jlong handle, jintArray pixels, jint w, jint h,
    jint timestamp, jboolean lossless, jint quality, jint alphaQuality,
    jint preset, jboolean sharp) {
  auto data = rgba(env, pixels, w, h);
  if (data.empty())
    return;
  WebPConfig config;
  WebPConfigPreset(&config, static_cast<WebPPreset>(preset), quality);
  config.lossless = lossless;
  config.alpha_quality = alphaQuality;
  config.use_sharp_yuv = sharp;
  config.exact = 1;
  WebPPicture pic;
  WebPPictureInit(&pic);
  pic.width = w;
  pic.height = h;
  pic.use_argb = 1;
  auto encoder = reinterpret_cast<WebPAnimEncoder *>(handle);
  if (!encoder) {
    fail(env, "Invalid WebP animation encoder");
    return;
  }
  if (!WebPPictureImportRGBA(&pic, data.data(), w * 4) ||
      !WebPAnimEncoderAdd(encoder, &pic, timestamp, &config))
    fail(env, WebPAnimEncoderGetError(encoder));
  WebPPictureFree(&pic);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_animationFinish(
    JNIEnv *env, jobject, jlong handle, jint timestamp) {
  auto encoder = reinterpret_cast<WebPAnimEncoder *>(handle);
  if (!encoder) {
    fail(env, "Invalid WebP animation encoder");
    return nullptr;
  }
  WebPData out;
  WebPDataInit(&out);
  if (!WebPAnimEncoderAdd(encoder, nullptr, timestamp, nullptr) ||
      !WebPAnimEncoderAssemble(encoder, &out)) {
    fail(env, WebPAnimEncoderGetError(encoder));
    return nullptr;
  }
  auto result = bytes(env, out.bytes, out.size);
  WebPDataClear(&out);
  return result;
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_animationClose(
    JNIEnv *, jobject, jlong handle) {
  if (handle)
    WebPAnimEncoderDelete(reinterpret_cast<WebPAnimEncoder *>(handle));
}
#include <gif_lib.h>
extern "C" int GifQuantizeBuffer(unsigned int, unsigned int, int *,
                                 const GifByteType *, const GifByteType *,
                                 const GifByteType *, GifByteType *,
                                 GifColorType *);
struct GifOutput {
  std::vector<unsigned char> data;
  GifFileType *gif;
};
static int gifWrite(GifFileType *gif, const GifByteType *data, int n) {
  auto out = static_cast<GifOutput *>(gif->UserData);
  out->data.insert(out->data.end(), data, data + n);
  return n;
}
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_gifStart(
    JNIEnv *env, jobject, jint w, jint h, jint repeats, jstring comment) {
  auto output = new GifOutput();
  int error;
  output->gif = EGifOpen(output, gifWrite, &error);
  if (!output->gif) {
    delete output;
    fail(env, "Could not start GIF");
    return 0;
  }
  EGifSetGifVersion(output->gif, true);
  EGifPutScreenDesc(output->gif, w, h, 8, 255, nullptr);
  if (repeats >= 0) {
    unsigned char count[3] = {1, static_cast<unsigned char>(repeats & 255),
                              static_cast<unsigned char>((repeats >> 8) & 255)};
    EGifPutExtensionLeader(output->gif, APPLICATION_EXT_FUNC_CODE);
    EGifPutExtensionBlock(output->gif, 11, "NETSCAPE2.0");
    EGifPutExtensionBlock(output->gif, 3, count);
    EGifPutExtensionTrailer(output->gif);
  }
  const char *text = env->GetStringUTFChars(comment, nullptr);
  if (!text) {
    EGifCloseFile(output->gif, &error);
    delete output;
    return 0;
  }
  if (text[0])
    EGifPutComment(output->gif, text);
  env->ReleaseStringUTFChars(comment, text);
  return reinterpret_cast<jlong>(output);
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_gifAdd(
    JNIEnv *env, jobject, jlong handle, jintArray pixels, jint w, jint h,
    jint delay, jint disposal, jboolean interlace) {
  auto output = reinterpret_cast<GifOutput *>(handle);
  if (!output || !output->gif) {
    fail(env, "Invalid GIF encoder");
    return;
  }
  auto data = rgba(env, pixels, w, h);
  if (data.empty())
    return;
  const size_t count = static_cast<size_t>(w) * h;
  std::vector<GifByteType> r(count), g(count), b(count), indices(count);
  bool transparent = false;
  GifByteType fillR = 0, fillG = 0, fillB = 0;
  for (size_t i = 0; i < count; i++) {
    if (data[i * 4 + 3] >= 128) {
      fillR = data[i * 4];
      fillG = data[i * 4 + 1];
      fillB = data[i * 4 + 2];
      break;
    }
  }
  for (size_t i = 0; i < count; i++) {
    if (data[i * 4 + 3] < 128) {
      transparent = true;
      r[i] = fillR;
      g[i] = fillG;
      b[i] = fillB;
    } else {
      r[i] = data[i * 4];
      g[i] = data[i * 4 + 1];
      b[i] = data[i * 4 + 2];
    }
  }
  auto map = GifMakeMapObject(256, nullptr);
  int colors = transparent ? 255 : 256;
  if (!map || GifQuantizeBuffer(w, h, &colors, r.data(), g.data(), b.data(),
                                indices.data(), map->Colors) == GIF_ERROR) {
    if (map)
      GifFreeMapObject(map);
    fail(env, "GIF color quantization failed");
    return;
  }
  // giflib's quantizer bins at 5-bit precision; recover each palette centroid
  // from the original 8-bit samples.
  uint64_t sums[256][4]{};
  for (size_t i = 0; i < count; i++)
    if (data[i * 4 + 3] >= 128) {
      auto color = indices[i];
      sums[color][0] += data[i * 4];
      sums[color][1] += data[i * 4 + 1];
      sums[color][2] += data[i * 4 + 2];
      sums[color][3]++;
    }
  for (int i = 0; i < 256; i++)
    if (sums[i][3]) {
      auto n = sums[i][3];
      map->Colors[i].Red = (sums[i][0] + n / 2) / n;
      map->Colors[i].Green = (sums[i][1] + n / 2) / n;
      map->Colors[i].Blue = (sums[i][2] + n / 2) / n;
    }
  if (transparent)
    for (size_t i = 0; i < count; i++)
      if (data[i * 4 + 3] < 128)
        indices[i] = 255;
  GraphicsControlBlock control{disposal, false, (delay + 5) / 10,
                               transparent ? 255 : NO_TRANSPARENT_COLOR};
  unsigned char extension[4];
  EGifGCBToExtension(&control, extension);
  EGifPutExtension(output->gif, GRAPHICS_EXT_FUNC_CODE, 4, extension);
  bool ok =
      EGifPutImageDesc(output->gif, 0, 0, w, h, interlace, map) != GIF_ERROR;
  if (interlace) {
    int offsets[4] = {0, 4, 2, 1}, steps[4] = {8, 8, 4, 2};
    for (int pass = 0; pass < 4; pass++)
      for (int y = offsets[pass]; y < h; y += steps[pass])
        ok = ok &&
             EGifPutLine(output->gif, indices.data() + static_cast<size_t>(y) * w, w) != GIF_ERROR;
  } else
    for (int y = 0; y < h; y++)
      ok = ok &&
           EGifPutLine(output->gif, indices.data() + static_cast<size_t>(y) * w, w) != GIF_ERROR;
  GifFreeMapObject(map);
  if (!ok)
    fail(env, "GIF encoding failed");
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_gifFinish(JNIEnv *env,
                                                                jobject,
                                                                jlong handle) {
  auto out = reinterpret_cast<GifOutput *>(handle);
  if (!out || !out->gif) {
    fail(env, "Invalid GIF encoder");
    return nullptr;
  }
  int error;
  int result = EGifCloseFile(out->gif, &error);
  out->gif = nullptr;
  if (result == GIF_ERROR) {
    fail(env, "GIF finalization failed");
    return nullptr;
  }
  return bytes(env, out->data.data(), out->data.size());
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_nielstron_brushkin_codec_NativeExport_gifClose(JNIEnv *,
                                                               jobject,
                                                               jlong handle) {
  auto out = reinterpret_cast<GifOutput *>(handle);
  if (!out)
    return;
  if (out->gif) {
    int error;
    EGifCloseFile(out->gif, &error);
  }
  delete out;
}
