// Force-included (-include) when building the FidelityFX SDK 1.1.4 sources on Linux.
// Supplies the MSVC-only helpers the SDK uses; no SDK behaviour is changed.
#pragma once
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <wchar.h>
#include <math.h>
#ifdef __cplusplus
#include <cstddef>
#include <cstring>
#include <cmath>
#include <codecvt>
#include <locale>
#include <string>
template <typename T, size_t N> constexpr size_t ffx_countof_(T (&)[N]) { return N; }
#define _countof(a) ffx_countof_(a)

// Bounded copies; like the MSVC versions they always terminate (truncating instead of aborting).
template <size_t N> inline int wcscpy_s(wchar_t (&dst)[N], const wchar_t *src) {
    wcsncpy(dst, src, N - 1); dst[N - 1] = 0; return 0;
}
inline int wcscpy_s(wchar_t *dst, size_t n, const wchar_t *src) {
    if (!n) return 22; wcsncpy(dst, src, n - 1); dst[n - 1] = 0; return 0;
}
template <size_t N> inline int strcpy_s(char (&dst)[N], const char *src) {
    strncpy(dst, src, N - 1); dst[N - 1] = 0; return 0;
}
inline int strcpy_s(char *dst, size_t n, const char *src) {
    if (!n) return 22; strncpy(dst, src, n - 1); dst[n - 1] = 0; return 0;
}
template <size_t N> inline int sprintf_s(char (&dst)[N], const char *fmt, ...) {
    va_list a; va_start(a, fmt); int r = vsnprintf(dst, N, fmt, a); va_end(a); return r;
}
inline int sprintf_s(char *dst, size_t n, const char *fmt, ...) {
    va_list a; va_start(a, fmt); int r = vsnprintf(dst, n, fmt, a); va_end(a); return r;
}
#endif
#ifndef FFX_UNUSED
#define FFX_UNUSED(x) ((void)(x))
#endif
