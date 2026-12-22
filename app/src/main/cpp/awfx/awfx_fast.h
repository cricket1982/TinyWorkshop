// awfx_fast.h - cheap versions of two maths calls that every Airwindows effect makes per sample for its dither.
// tools/gen_airwindows.py rewrites the effect sources to use them, and turns `long double` into `double`:
// on 64-bit ARM `long double` is 128 bits wide and done in software, which cost more than most of the effects themselves.
#pragma once
#include <cstdint>
#include <cstring>

// exponent as frexp() gives it (x = m * 2^e with 0.5 <= |m| < 1); 0 for zero
inline void awExpon(float x, int *e) {
    uint32_t b;
    std::memcpy(&b, &x, 4);
    int k = (int)((b >> 23) & 0xff);
    *e = k ? k - 126 : ((b & 0x7fffff) ? -126 : 0);
}
// 2^n for n inside the normal range of a double
inline double awPow2(int n) {
    uint64_t b = (uint64_t)(int64_t)(n + 1023) << 52;
    double d;
    std::memcpy(&d, &b, 8);
    return d;
}
