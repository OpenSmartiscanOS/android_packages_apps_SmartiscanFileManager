// Minimal streaming adapter to AOSP liblzma. Rust owns every path and output file.
#include "7z.h"
#include "7zCrc.h"
#include "7zFile.h"
#include <pthread.h>
#include <stdlib.h>
#include <stddef.h>

static pthread_once_t once = PTHREAD_ONCE_INIT;
typedef union { size_t n; max_align_t align; } Header;
typedef struct { ISzAlloc vt; size_t left; } Pool;
static void *take(ISzAllocPtr p, size_t n) {
    Pool *pool = (Pool *)p;
    if (!n || n > pool->left || pool->left - n < sizeof(Header)) return NULL;
    Header *h = malloc(sizeof(Header) + n);
    if (!h) return NULL;
    h->n = sizeof(Header) + n;
    pool->left -= h->n;
    return h + 1;
}
static void release(ISzAllocPtr p, void *address) {
    if (!address) return;
    Header *h = (Header *)address - 1;
    ((Pool *)p)->left += h->n;
    free(h);
}

typedef int (*Sink)(void *, const UInt16 *, size_t, int, const Byte *, size_t);
int fm_read_seven(const char *path, void *opaque, Sink write_entry, UInt64 budget) {
    pthread_once(&once, CrcGenerateTable);
    Pool pool = {{take, release}, 96u << 20};
    CFileInStream file = {0};
    FileInStream_CreateVTable(&file);
    if (InFile_Open(&file.file, path)) return 0;
    Byte look[1 << 15];
    CLookToRead2 in = {0};
    LookToRead2_CreateVTable(&in, 0);
    in.realStream = &file.vt;
    in.buf = look;
    in.bufSize = sizeof(look);
    CSzArEx db;
    SzArEx_Init(&db);
    UInt32 block = (UInt32)-1;
    Byte *buffer = NULL;
    size_t capacity = 0;
    int ok = 0;
    if (SzArEx_Open(&db, &in.vt, &pool.vt, &pool.vt) || db.NumFiles > 4096) goto done;
    for (UInt32 i = 0; i < db.NumFiles; ++i) {
        UInt16 name[1025];
        size_t n = SzArEx_GetFileNameUtf16(&db, i, NULL);
        if (n < 2 || n > 1025 || SzArEx_GetFileNameUtf16(&db, i, name) != n) goto done;
        if (SzBitWithVals_Check(&db.Attribs, i)) {
            UInt32 attr = db.Attribs.Vals[i];
            if ((attr & 0x400) || ((attr >> 16) & 0170000) == 0120000) goto done;
        }
        UInt64 len = SzArEx_GetFileSize(&db, i);
        if (len > budget || len > (64u << 20)) goto done;
        budget -= len;
        size_t offset = 0, size = 0;
        int dir = !!SzArEx_IsDir(&db, i);
        if (!dir && SzArEx_Extract(&db, &in.vt, i, &block, &buffer, &capacity,
                                  &offset, &size, &pool.vt, &pool.vt)) goto done;
        if (size != len || offset > capacity || size > capacity - offset) goto done;
        if (!write_entry(opaque, name, n - 1, dir, size ? buffer + offset : look, size)) goto done;
    }
    ok = 1;
done:
    release(&pool.vt, buffer);
    SzArEx_Free(&db, &pool.vt);
    File_Close(&file.file);
    return ok;
}
