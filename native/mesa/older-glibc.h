/* Included into every file of Mesa, so that it also works with the older glibc of Flatpak's runtimes (2.34 and later).
 * Only the names of functions change here; Mesa does not use what is new in them. */
#if defined(__aarch64__) && defined(__linux__)
/* glibc 2.43 has new versions of these, and the linker takes the newest. (They differ in how errno is set.) */
__asm__(".symver acosf, acosf@GLIBC_2.17");
__asm__(".symver asinf, asinf@GLIBC_2.17");
__asm__(".symver atan2f, atan2f@GLIBC_2.17");
/* Since 2.38 strtol() and sscanf() are other functions, which also read 0b101. (Mesa's own files have _GNU_SOURCE from the
 * command line; the libraries it brings along set it later, which this must not come before.) */
#ifdef _GNU_SOURCE
#include <features.h>
#undef __GLIBC_USE_C23_STRTOL
#define __GLIBC_USE_C23_STRTOL 0
#endif
#endif
