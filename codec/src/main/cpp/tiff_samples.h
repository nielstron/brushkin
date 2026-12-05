#pragma once

#include "tiff_color.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
#include <tiffio.h>

namespace {

// The RGBA convenience interface only handles selected unsigned sample depths.
// libtiff's strip/tile API still decompresses these other sample layouts and
// converts byte-aligned values to native byte order.
struct TiffSamples {
  uint16_t photo = PHOTOMETRIC_MINISBLACK, bits = 1, format = SAMPLEFORMAT_UINT;
  uint16_t count = 1, planar = PLANARCONFIG_CONTIG;
  int colors = 0, alpha = -1;
  bool associated = false;

  explicit TiffSamples(TIFF *tif) {
    TIFFGetField(tif, TIFFTAG_PHOTOMETRIC, &photo);
    TIFFGetFieldDefaulted(tif, TIFFTAG_BITSPERSAMPLE, &bits);
    TIFFGetFieldDefaulted(tif, TIFFTAG_SAMPLEFORMAT, &format);
    TIFFGetFieldDefaulted(tif, TIFFTAG_SAMPLESPERPIXEL, &count);
    TIFFGetFieldDefaulted(tif, TIFFTAG_PLANARCONFIG, &planar);
    switch (photo) {
    case PHOTOMETRIC_MINISBLACK: case PHOTOMETRIC_MINISWHITE: colors = 1; break;
    case PHOTOMETRIC_RGB: colors = 3; break;
    case PHOTOMETRIC_CIELAB: case PHOTOMETRIC_ICCLAB: {
      // tiffLabToSrgb uses D50. Leave images specifying a different illuminant
      // with libtiff's white-point-aware converter.
      float *white = nullptr;
      if (bits == 8 && (!TIFFGetField(tif, TIFFTAG_WHITEPOINT, &white) ||
          (std::abs(white[0] - .3457f) < .001f && std::abs(white[1] - .3585f) < .001f)))
        colors = 3;
      break;
    }
    case PHOTOMETRIC_SEPARATED: {
      uint16_t ink = INKSET_CMYK;
      TIFFGetFieldDefaulted(tif, TIFFTAG_INKSET, &ink);
      if (ink == INKSET_CMYK) colors = 4;
      break;
    }
    }
    uint16_t extras = 0, *types = nullptr;
    if (TIFFGetField(tif, TIFFTAG_EXTRASAMPLES, &extras, &types) && extras <= count) {
      for (int i = 0; i < extras; ++i) {
        if (types[i] == EXTRASAMPLE_ASSOCALPHA || types[i] == EXTRASAMPLE_UNASSALPHA) {
          alpha = count - extras + i;
          associated = types[i] == EXTRASAMPLE_ASSOCALPHA;
          break;
        }
      }
    }
  }

  bool useSampleReader() const {
    if (colors == 0 || count < colors || (alpha >= 0 && alpha < colors)) return false;
    if (format == SAMPLEFORMAT_IEEEFP) return bits == 32 || bits == 64;
    if (format != SAMPLEFORMAT_UINT && format != SAMPLEFORMAT_INT && format != SAMPLEFORMAT_VOID)
      return false;
    if (!bits || (bits > 16 && bits != 32)) return false;
    return format == SAMPLEFORMAT_INT || (bits != 1 && bits != 2 && bits != 4 && bits != 8 && bits != 16) ||
           bits == 32 || (photo == PHOTOMETRIC_SEPARATED && (bits == 16 || associated)) ||
           (photo == PHOTOMETRIC_MINISWHITE && associated) ||
           photo == PHOTOMETRIC_CIELAB || photo == PHOTOMETRIC_ICCLAB;
  }

  double sample(const uint8_t *row, uint64_t index) const {
    const uint64_t bit = index * bits;
    const uint8_t *p = row + bit / 8;
    if (format == SAMPLEFORMAT_IEEEFP) {
      if (bits == 32) { float f; std::memcpy(&f, p, sizeof f); return f; }
      double f; std::memcpy(&f, p, sizeof f); return f;
    }
    uint32_t raw = 0;
    if (bits == 32) std::memcpy(&raw, p, sizeof raw);
    else if (bits == 16) { uint16_t v; std::memcpy(&v, p, sizeof v); raw = v; }
    else if (bits == 8) raw = *p;
    else {
      // Packed values use most significant bit first in libtiff's decoded rows.
      for (unsigned i = 0; i < bits; ++i) {
        const uint64_t offset = bit + i;
        raw = (raw << 1) | ((row[offset / 8] >> (7 - offset % 8)) & 1u);
      }
    }
    if (format == SAMPLEFORMAT_INT) raw ^= uint32_t{1} << (bits - 1);
    return raw / static_cast<double>((uint64_t{1} << bits) - 1);
  }

  uint32_t color(const std::array<double, 5> &s) const {
    const auto clamp = [](double v) { return !(v > 0.0) ? 0.0 : std::min(1.0, v); };
    const auto byte = [&](double v) { return static_cast<uint32_t>(std::lround(clamp(v) * 255)); };
    const double opacity = alpha >= 0 ? clamp(s[colors]) : 1.0;
    if (opacity == 0.0) return 0;
    // Convert straight components: inversion (white-is-zero) and conversion from
    // inks or Lab do not commute with multiplication by alpha.
    const auto channel = [&](int index) {
      return clamp(associated ? s[index] / opacity : s[index]);
    };
    double r = channel(0), g = r, b = r;
    if (photo == PHOTOMETRIC_CIELAB || photo == PHOTOMETRIC_ICCLAB) {
      const uint32_t rgb = tiffLabToSrgb(byte(r), byte(channel(1)), byte(channel(2)), photo == PHOTOMETRIC_ICCLAB);
      r = TIFFGetR(rgb) / 255.0; g = TIFFGetG(rgb) / 255.0; b = TIFFGetB(rgb) / 255.0;
    } else if (photo == PHOTOMETRIC_RGB) {
      g = channel(1); b = channel(2);
    } else if (photo == PHOTOMETRIC_SEPARATED) {
      const double white = 1.0 - channel(3);
      r = (1.0 - channel(0)) * white;
      g = (1.0 - channel(1)) * white;
      b = (1.0 - channel(2)) * white;
    } else if (photo == PHOTOMETRIC_MINISWHITE) {
      r = g = b = 1.0 - r;
    }
    return byte(r * opacity) | (byte(g * opacity) << 8) |
           (byte(b * opacity) << 16) | (byte(opacity) << 24);
  }
};

bool readTiffSamples(TIFF *tif, const TiffSamples &s, uint32_t w, uint32_t h,
                     uint16_t orientation, std::vector<uint32_t> &raster) {
  const bool tiled = TIFFIsTiled(tif);
  const bool separate = s.planar == PLANARCONFIG_SEPARATE;
  uint32_t bw = w, bh = h;
  if (tiled) {
    TIFFGetField(tif, TIFFTAG_TILEWIDTH, &bw);
    TIFFGetField(tif, TIFFTAG_TILELENGTH, &bh);
  } else {
    TIFFGetFieldDefaulted(tif, TIFFTAG_ROWSPERSTRIP, &bh);
    bh = std::min(bh, h);
  }
  if (!bw || !bh) return false;
  const uint64_t stride = tiled ? TIFFTileRowSize64(tif) : TIFFScanlineSize64(tif);
  const uint64_t packed = (static_cast<uint64_t>(bw) * (separate ? 1 : s.count) * s.bits + 7) / 8;
  if (stride < packed || stride > (1ULL << 30) / bh) return false;
  const size_t blockSize = static_cast<size_t>(stride * bh);
  const int channels = s.colors + (s.alpha >= 0);
  std::array<std::vector<uint8_t>, 5> blocks;
  for (int c = 0; c < (separate ? channels : 1); ++c)
    blocks[c].resize(blockSize);

  const bool flipX = orientation == 2 || orientation == 3 || orientation == 7 || orientation == 8;
  const bool flipY = orientation == 3 || orientation == 4 || orientation == 6 || orientation == 7;
  for (uint32_t y = 0; y < h; y += bh) {
    const uint32_t rows = std::min(bh, h - y);
    for (uint32_t x = 0; x < w; x += bw) {
      const uint32_t cols = std::min(bw, w - x);
      for (int c = 0; c < (separate ? channels : 1); ++c) {
        const uint16_t plane = c == s.colors ? s.alpha : c;
        const tmsize_t actual = tiled
            ? TIFFReadEncodedTile(tif, TIFFComputeTile(tif, x, y, 0, plane), blocks[c].data(), blockSize)
            : TIFFReadEncodedStrip(tif, TIFFComputeStrip(tif, y, plane), blocks[c].data(), blockSize);
        if (actual < 0 || static_cast<uint64_t>(actual) < stride * rows) return false;
      }
      for (uint32_t dy = 0; dy < rows; ++dy) {
        const uint32_t destY = flipY ? h - 1 - y - dy : y + dy;
        for (uint32_t dx = 0; dx < cols; ++dx) {
          std::array<double, 5> values{};
          for (int c = 0; c < channels; ++c) {
            const auto &block = blocks[separate ? c : 0];
            const int channel = c == s.colors ? s.alpha : c;
            const uint64_t index = separate ? dx : static_cast<uint64_t>(dx) * s.count + channel;
            values[c] = s.sample(block.data() + dy * stride, index);
          }
          const uint32_t destX = flipX ? w - 1 - x - dx : x + dx;
          raster[static_cast<size_t>(destY) * w + destX] = s.color(values);
        }
      }
    }
  }
  return true;
}
} // namespace
