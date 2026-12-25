/*
 * lwIP arch/cc.h for QPlay (Android NDK + host test build).
 * lwIP itself is BSD 3-clause; see third_party/lwip/COPYING.
 */
#ifndef QPLAY_LWIP_ARCH_CC_H
#define QPLAY_LWIP_ARCH_CC_H

#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>

/* Android (arm64/armv7) and the host test machine are little-endian.
 * glibc's endian.h (pulled in via stdlib) may already define BYTE_ORDER. */
#ifndef BYTE_ORDER
#define BYTE_ORDER LITTLE_ENDIAN
#endif

typedef uint8_t u8_t;
typedef int8_t s8_t;
typedef uint16_t u16_t;
typedef int16_t s16_t;
typedef uint32_t u32_t;
typedef int32_t s32_t;
typedef uintptr_t mem_ptr_t;

#define U8_F "u"
#define S8_F "d"
#define U16_F "u"
#define S16_F "d"
#define U32_F "u"
#define S32_F "d"
#define X8_F "x"
#define X16_F "x"
#define X32_F "x"
#define SZT_F "zu"

#define LWIP_PLATFORM_DIAG(x) do { printf x; } while (0)
#define LWIP_PLATFORM_ASSERT(x) do { \
    fprintf(stderr, "lwIP assert: %s (%s:%d)\n", (x), __FILE__, __LINE__); \
    abort(); \
  } while (0)

#endif /* QPLAY_LWIP_ARCH_CC_H */
