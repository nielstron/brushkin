#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

// TIFF CIELab stores a* and b* as signed bytes. ICCLab uses 128 for neutral.
// Convert unprofiled D50 Lab to the same sRGB space as the rest of the editor.
static inline uint32_t tiffLabToSrgb(uint8_t l, uint8_t a, uint8_t b, bool iccLab) {
  const auto chroma = [iccLab](int value) {
    if (iccLab) return value - 128;
    return value < 128 ? value : value - 256;
  };
  const double fy = (l * (100.0 / 255.0) + 16.0) / 116.0;
  const auto inverseLab = [](double f) {
    constexpr double delta = 6.0 / 29.0;
    return f > delta ? f * f * f : 3.0 * delta * delta * (f - 4.0 / 29.0);
  };
  const double x = 0.96422 * inverseLab(fy + chroma(a) / 500.0);
  const double y = inverseLab(fy);
  const double z = 0.82521 * inverseLab(fy - chroma(b) / 200.0);

  // The matrix includes Bradford adaptation from D50 to the sRGB D65 white point.
  const auto encode = [](double linear) -> uint32_t {
    linear = std::min(1.0, std::max(0.0, linear));
    const double srgb = linear <= 0.0031308 ? 12.92 * linear : 1.055 * std::pow(linear, 1.0 / 2.4) - 0.055;
    return static_cast<uint32_t>(std::lround(srgb * 255.0));
  };
  const uint32_t r = encode( 3.1338561 * x - 1.6168667 * y - 0.4906146 * z);
  const uint32_t g = encode(-0.9787684 * x + 1.9161415 * y + 0.0334540 * z);
  const uint32_t blue = encode(0.0719453 * x - 0.2289914 * y + 1.4052427 * z);
  return 0xFF000000u | (blue << 16) | (g << 8) | r;
}
