#include <stdlib.h>

#if defined(_WIN32)
#include <malloc.h>
#define USABLE_SIZE(p) _msize(p)
#elif defined(__APPLE__)
#include <malloc/malloc.h>
#define USABLE_SIZE(p) malloc_size(p)
#else
#include <malloc.h>
#define USABLE_SIZE(p) malloc_usable_size(p)
#endif

void ltc_secure_free(void *p)
{
    volatile unsigned char *bytes = p;
    size_t size;
    if (!p) return;
    size = USABLE_SIZE(p);
    while (size--) *bytes++ = 0;
    free(p);
}
