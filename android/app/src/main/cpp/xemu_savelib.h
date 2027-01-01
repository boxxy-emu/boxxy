/* The save library: see xemu_savelib.c. */
#ifndef XEMU_SAVELIB_H
#define XEMU_SAVELIB_H

#include <stdbool.h>
#include <stdint.h>

typedef enum {
    SAVELIB_BEFORE_LOAD,    /* take what the load is about to replace */
    SAVELIB_AFTER_LOAD,     /* note what came with the state */
    SAVELIB_START,          /* a normal start: put the newest saves back */
    SAVELIB_AFTER_UNDO,     /* back to before the last load (or undo) */
} SavelibWhen;

/* The whole disk, by byte offset. */
typedef struct SavelibIO {
    bool (*read)(void *opaque, uint64_t off, void *buf, uint32_t len);
    bool (*write)(void *opaque, uint64_t off, const void *buf, uint32_t len);
    bool (*flush)(void *opaque);
    void *opaque;
} SavelibIO;

/* disk_id changes when the image is another file. */
bool savelib_run(const char *dir, const SavelibIO *io, uint64_t disk_id,
                 SavelibWhen when);

void xemu_savelib(const char *hdd_path, SavelibWhen when);

#endif
