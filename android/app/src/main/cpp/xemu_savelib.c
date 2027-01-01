/*
 * The save library: in-game saves survive loading a save state.
 *
 * A save state holds the whole hard disk, so loading one takes every game's
 * saves back to when it was made.  Boxxy keeps its own copy of each save
 * (E:\UDATA\<title>\<save>), taken just before a load, and puts the newest one
 * back the next time a game is started normally, before the console runs.
 * Never under a running game: it holds parts of the disk in memory.
 *
 * Which copy is newest cannot be told from dates: Halo and Halo 2 rewrite
 * their saves without changing them.  So the library remembers what every save
 * was when the disk last came from somewhere else (a load, a start): the
 * baseline.  A save that differs from it was written by a game since, and is
 * the newest there is; one that is gone was deleted by the user, and stays
 * deleted.  One that is the same only came with a state: it is taken if the
 * library has nothing newer.
 *
 * With the saves goes what a game keeps beside them in E:\TDATA\<title>, its
 * options mostly: without them KOTOR finds its save but says "unable to load
 * game options".  Not the downloads and updates there ($c, $u), which stay as
 * they are on the disk.
 *
 * Files, in savelib/ beside the disk image: "index" (text, replaced as a
 * whole) and <title>-<save>/<contents hash>.sav, one per version.
 *
 * SAVELIB_TEST builds this file alone, to run on a disk image on a desktop.
 */
#ifndef SAVELIB_TEST
#include "qemu/osdep.h"
#include "qemu/main-loop.h"
#include "qemu/timer.h"
#include "system/block-backend.h"
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "xemu-android", __VA_ARGS__)
#else
#include <stdio.h>
#define LOGI(...) do { printf(__VA_ARGS__); putchar('\n'); } while (0)
#endif
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include "xemu_savelib.h"

/* ---- The disk ---------------------------------------------------------- */

#define E_START   0xABE80000ull       /* the same on every Xbox disk */
#define E_SIZE    0x1312D6000ull
#define DIRENT    64
#define MAX_NODES 4096                /* files and folders in one save */
#define MAX_SAVE  (64u << 20)
#define FAT_END   0xFFFFFFFFu

typedef struct Fatx {
    SavelibIO io;
    uint32_t cs, count;               /* cluster size; clusters are 1..count */
    uint64_t fat_off, data_off;
    uint32_t *fat;
    uint32_t fat_len, next_free;
} Fatx;

static uint32_t rd32(const uint8_t *p)
{
    return p[0] | p[1] << 8 | p[2] << 16 | (uint32_t)p[3] << 24;
}

static void wr32(uint8_t *p, uint32_t v)
{
    p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24;
}

static uint64_t cluster_off(const Fatx *f, uint32_t c)
{
    return f->data_off + (uint64_t)(c - 1) * f->cs;
}

static void fatx_close(Fatx *f)
{
    free(f->fat);
    f->fat = NULL;
}

static bool fatx_open(Fatx *f, const SavelibIO *io)
{
    uint8_t sb[16];

    memset(f, 0, sizeof(*f));
    f->io = *io;
    if (!io->read(io->opaque, E_START, sb, sizeof(sb)) ||
        memcmp(sb, "FATX", 4)) {
        return false;
    }
    f->cs = rd32(sb + 8) * 512;
    if (f->cs < 4096 || f->cs > (1u << 20) || (f->cs & (f->cs - 1)) ||
        rd32(sb + 12) != 1) {
        return false;
    }
    uint32_t entries = E_SIZE / f->cs + 1;
    if (entries < 0xFFF0) {
        return false;                 /* 16-bit table: never this partition */
    }
    f->fat_len = (entries * 4 + 4095) & ~4095u;
    f->fat_off = E_START + 4096;
    f->data_off = f->fat_off + f->fat_len;
    f->count = (E_START + E_SIZE - f->data_off) / f->cs;
    f->next_free = 2;
    f->fat = malloc(f->fat_len);
    if (!f->fat || !io->read(io->opaque, f->fat_off, f->fat, f->fat_len)) {
        fatx_close(f);
        return false;
    }
    return true;
}

/* The clusters of a chain, or NULL if it is broken.  Host is little-endian. */
static uint32_t *chain_of(const Fatx *f, uint32_t c, uint32_t max, uint32_t *n)
{
    uint32_t *v = NULL, cap = 0;

    *n = 0;
    while (c != FAT_END) {
        if (c < 1 || c > f->count || *n >= max) {
            free(v);
            return NULL;
        }
        if (*n == cap) {
            cap = cap ? cap * 2 : 16;
            uint32_t *nv = realloc(v, cap * sizeof(*v));
            if (!nv) {
                free(v);
                return NULL;
            }
            v = nv;
        }
        v[(*n)++] = c;
        c = f->fat[c];
    }
    return v;
}

/* Reads or writes len bytes along a chain, neighbours in one go. */
static bool chain_io(const Fatx *f, const uint32_t *v, uint32_t n,
                     uint8_t *buf, uint32_t len, bool write)
{
    for (uint32_t i = 0; i < n && len; ) {
        uint32_t run = 1;
        while (i + run < n && v[i + run] == v[i] + run &&
               run < (1u << 20) / f->cs) {
            run++;
        }
        uint32_t k = run * f->cs < len ? run * f->cs : len;
        bool ok = write ? f->io.write(f->io.opaque, cluster_off(f, v[i]), buf, k)
                        : f->io.read(f->io.opaque, cluster_off(f, v[i]), buf, k);
        if (!ok) {
            return false;
        }
        buf += k;
        len -= k;
        i += run;
    }
    return len == 0;
}

typedef struct Dir {
    uint32_t *chain, n;
    uint8_t *data;
    uint32_t slots;                   /* entries that fit */
    uint32_t used;                    /* up to the end marker */
} Dir;

static void dir_free(Dir *d)
{
    free(d->chain);
    free(d->data);
    memset(d, 0, sizeof(*d));
}

static bool dir_read(const Fatx *f, uint32_t cluster, Dir *d)
{
    memset(d, 0, sizeof(*d));
    d->chain = chain_of(f, cluster, 256, &d->n);
    if (!d->chain) {
        return false;
    }
    uint32_t len = d->n * f->cs;
    d->data = malloc(len);
    if (!d->data || !chain_io(f, d->chain, d->n, d->data, len, false)) {
        dir_free(d);
        return false;
    }
    d->slots = len / DIRENT;
    while (d->used < d->slots && d->data[d->used * DIRENT] != 0xFF &&
           d->data[d->used * DIRENT] != 0x00) {
        d->used++;
    }
    return true;
}

static bool ent_live(const uint8_t *e)
{
    return e[0] >= 1 && e[0] <= 42;
}

static bool ent_is_dir(const uint8_t *e)
{
    return e[1] & 0x10;
}

/* Downloaded content, updates: big, and not a save. */
static bool ent_is_download(const uint8_t *e)
{
    return ent_live(e) && e[2] == '$';
}

static int hexval(char c)
{
    return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 :
           c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
}

static bool same_name(const uint8_t *e, const char *name)
{
    size_t n = strlen(name);
    return ent_live(e) && e[0] == n && !strncasecmp((const char *)e + 2, name, n);
}

static uint8_t *dir_find(const Dir *d, const char *name, bool folder)
{
    for (uint32_t i = 0; i < d->used; i++) {
        uint8_t *e = d->data + i * DIRENT;
        if (same_name(e, name) && ent_is_dir(e) == folder) {
            return e;
        }
    }
    return NULL;
}

/* ---- A save in memory --------------------------------------------------- */

typedef struct Node {
    int32_t parent;                   /* -1: directly in the save's folder */
    uint8_t ent[DIRENT];
    uint8_t *data;
} Node;

typedef struct Tree {
    uint8_t self[DIRENT];             /* the folder's own entry */
    Node *node;
    uint32_t n;
    uint64_t bytes;
    uint64_t hash;
    uint32_t mtime;                   /* newest file: date << 16 | time */
} Tree;

static void tree_free(Tree *t)
{
    for (uint32_t i = 0; i < t->n; i++) {
        free(t->node[i].data);
    }
    free(t->node);
    memset(t, 0, sizeof(*t));
}

/* XXH64, short form: one lane of 8-byte words is ample for this. */
static uint64_t hash_mix(uint64_t h, const void *p, size_t n)
{
    const uint64_t P1 = 0x9E3779B185EBCA87ull, P2 = 0xC2B2AE3D27D4EB4Full,
                   P3 = 0x165667B19E3779F9ull;
    const uint8_t *b = p;
    uint64_t v[4] = { h + P1, h ^ P2, h + P3, h ^ P1 };

    size_t left = n;
    for (; left >= 32; left -= 32, b += 32) {
        for (int i = 0; i < 4; i++) {
            uint64_t w;
            memcpy(&w, b + i * 8, 8);
            v[i] += w * P2;
            v[i] = (v[i] << 31 | v[i] >> 33) * P1;
        }
    }
    for (int i = 0; i < 4; i++) {
        h = (h ^ v[i]) * P1 + P3;
        h ^= h >> 32;
    }
    for (; left; left--, b++) {
        h = (h ^ *b) * P1;
        h = h << 11 | h >> 53;
    }
    h ^= n;
    h = (h ^ h >> 33) * P2;
    h = (h ^ h >> 29) * P3;
    return h ^ h >> 32;
}

static void tree_seal(Tree *t)
{
    uint64_t h = 1;
    t->mtime = 0;
    for (uint32_t i = 0; i < t->n; i++) {
        Node *n = &t->node[i];
        uint32_t size = ent_is_dir(n->ent) ? 0 : rd32(n->ent + 48);
        h = hash_mix(h, &n->parent, sizeof(n->parent));
        h = hash_mix(h, n->ent, 2 + n->ent[0]);     /* length, kind, name */
        h = hash_mix(h, n->data, size);
        uint32_t m = (uint32_t)(n->ent[54] | n->ent[55] << 8) << 16 |
                     n->ent[52] | n->ent[53] << 8;
        if (m > t->mtime) {
            t->mtime = m;
        }
    }
    t->hash = h ? h : 1;
}

typedef enum {
    ALL,
    FILES,          /* a title's own files, which sit beside its save folders */
    NO_DOWNLOADS,   /* a title's data */
} Which;

static bool tree_read(const Fatx *f, const uint8_t *self, Tree *t, Which which)
{
    int32_t at = -1;

    memset(t, 0, sizeof(*t));
    memcpy(t->self, self, DIRENT);
    for (;;) {
        Dir d;
        const uint8_t *e = at < 0 ? t->self : t->node[at].ent;
        if (!dir_read(f, rd32(e + 44), &d)) {
            goto fail;
        }
        for (uint32_t i = 0; i < d.used; i++) {
            e = d.data + i * DIRENT;
            if (!ent_live(e) || (which == FILES && ent_is_dir(e)) ||
                (which == NO_DOWNLOADS && at < 0 && ent_is_download(e))) {
                continue;
            }
            uint32_t size = ent_is_dir(e) ? 0 : rd32(e + 48), nc = 0;
            t->bytes += size;
            Node *nn = t->n < MAX_NODES && t->bytes <= MAX_SAVE
                ? realloc(t->node, (t->n + 1) * sizeof(Node)) : NULL;
            if (!nn) {
                dir_free(&d);
                goto fail;
            }
            t->node = nn;
            Node *n = &t->node[t->n++];
            n->parent = at;
            memcpy(n->ent, e, DIRENT);
            n->data = NULL;
            if (size) {
                uint32_t *c = chain_of(f, rd32(e + 44), MAX_SAVE / f->cs + 1, &nc);
                n->data = malloc(size);
                bool ok = c && n->data && (uint64_t)nc * f->cs >= size &&
                          chain_io(f, c, nc, n->data, size, false);
                free(c);
                if (!ok) {
                    dir_free(&d);
                    goto fail;
                }
            }
        }
        dir_free(&d);
        do {
            at++;
        } while (at < (int32_t)t->n && !ent_is_dir(t->node[at].ent));
        if (at >= (int32_t)t->n) {
            break;
        }
    }
    tree_seal(t);
    return true;
fail:
    tree_free(t);
    return false;
}

/* ---- Writing to the disk (the console is not running) -------------------- */

/* A new chain for len bytes, in the table in memory only. 0: disk full. */
static uint32_t alloc_chain(Fatx *f, uint32_t clusters)
{
    uint32_t first = 0, prev = 0, c = f->next_free;

    for (; clusters; clusters--) {
        while (c <= f->count && f->fat[c]) {
            c++;
        }
        if (c > f->count) {
            return 0;
        }
        f->fat[c] = FAT_END;
        if (prev) {
            f->fat[prev] = c;
        } else {
            first = c;
        }
        prev = c++;
    }
    f->next_free = c;
    return first;
}

/* Writes the 4 KiB pages of the table that differ from the disk's. */
static bool fat_write(Fatx *f, uint32_t *was)
{
    for (uint32_t o = 0; o < f->fat_len; o += 4096) {
        uint8_t *now = (uint8_t *)f->fat + o, *old = (uint8_t *)was + o;
        if (memcmp(now, old, 4096)) {
            if (!f->io.write(f->io.opaque, f->fat_off + o, now, 4096)) {
                return false;
            }
            memcpy(old, now, 4096);
        }
    }
    return true;
}

/* Writes a folder's contents (everything whose parent is `at`) to new
 * clusters; its first cluster, or 0.  kept: a folder whose downloads go into
 * the new one as they are. */
static uint32_t folder_write(Fatx *f, Tree *t, int32_t at, const Dir *kept)
{
    uint32_t count = 0;
    for (uint32_t i = 0; kept && i < kept->used; i++) {
        count += ent_is_download(kept->data + i * DIRENT);
    }
    for (uint32_t i = 0; i < t->n; i++) {
        count += t->node[i].parent == at;
    }
    uint32_t len = (count * DIRENT + f->cs) & ~(f->cs - 1);  /* + end marker */
    uint8_t *dir = malloc(len), *e = dir;
    if (!dir) {
        return 0;
    }
    memset(dir, 0xFF, len);
    for (uint32_t i = 0; i < t->n; i++) {
        Node *n = &t->node[i];
        if (n->parent != at) {
            continue;
        }
        uint32_t first = 0, size = rd32(n->ent + 48);
        if (ent_is_dir(n->ent)) {
            first = folder_write(f, t, i, NULL);
            if (!first) {
                goto fail;
            }
        } else if (size) {
            uint32_t nc, *c;
            first = alloc_chain(f, (size + f->cs - 1) / f->cs);
            c = first ? chain_of(f, first, f->count, &nc) : NULL;
            bool ok = c && chain_io(f, c, nc, n->data, size, true);
            free(c);
            if (!ok) {
                goto fail;
            }
        }
        memcpy(e, n->ent, DIRENT);
        wr32(e + 44, first);
        e += DIRENT;
    }
    for (uint32_t i = 0; kept && i < kept->used; i++) {
        if (ent_is_download(kept->data + i * DIRENT)) {
            memcpy(e, kept->data + i * DIRENT, DIRENT);
            e += DIRENT;
        }
    }
    uint32_t nc, first = alloc_chain(f, len / f->cs);
    uint32_t *c = first ? chain_of(f, first, f->count, &nc) : NULL;
    bool ok = c && chain_io(f, c, nc, dir, len, true);
    free(c);
    free(dir);
    return ok ? first : 0;
fail:
    free(dir);
    return 0;
}

static void free_chain(Fatx *f, uint32_t c)
{
    uint32_t n, *v = chain_of(f, c, f->count, &n);
    for (uint32_t i = 0; v && i < n; i++) {
        f->fat[v[i]] = 0;
        if (v[i] < f->next_free) {
            f->next_free = v[i];
        }
    }
    free(v);
}

/*
 * Puts a folder into parent (a folder's first cluster), in place of one of the
 * same name.  In this order, each step on the disk before the next: the new
 * contents in free clusters, the table, then the one entry that shows them.
 * Cut off anywhere, the disk is as it was but for some space not reused.
 */
static bool folder_put(Fatx *f, uint32_t parent, Tree *t, Which which)
{
    uint32_t *was = malloc(f->fat_len);
    Tree old = { 0 };
    Dir d = { 0 }, kept = { 0 };
    bool ok = false;
    char name[43] = "";

    if (!was || !dir_read(f, parent, &d)) {
        free(was);
        return false;
    }
    memcpy(was, f->fat, f->fat_len);
    memcpy(name, t->self + 2, t->self[0]);

    uint8_t *e = dir_find(&d, name, true);
    uint32_t old_first = 0, slot;
    if (e) {
        slot = (e - d.data) / DIRENT;
        old_first = rd32(e + 44);
        if (!tree_read(f, e, &old, which) ||
            (which == NO_DOWNLOADS && !dir_read(f, old_first, &kept))) {
            goto out;                 /* not touching what can't be read */
        }
    } else {
        for (slot = 0; slot < d.used && d.data[slot * DIRENT] != 0xE5; slot++) {
        }
    }

    uint32_t first = folder_write(f, t, -1, kept.data ? &kept : NULL);
    if (!first) {
        goto out;
    }
    if (slot >= d.slots) {            /* the parent is full: another cluster */
        uint32_t more = alloc_chain(f, 1);
        uint8_t *blank = more ? malloc(f->cs) : NULL;
        uint32_t *nc = blank ? realloc(d.chain, (d.n + 1) * 4) : NULL;
        if (!nc) {
            free(blank);
            goto out;
        }
        memset(blank, 0xFF, f->cs);
        bool w = f->io.write(f->io.opaque, cluster_off(f, more), blank, f->cs);
        free(blank);
        d.chain = nc;
        f->fat[d.chain[d.n - 1]] = more;
        d.chain[d.n++] = more;
        if (!w) {
            goto out;
        }
    }
    if (!f->io.flush(f->io.opaque) || !fat_write(f, was) ||
        !f->io.flush(f->io.opaque)) {
        goto out;
    }

    uint8_t ent[DIRENT + 1];
    uint32_t in = slot * DIRENT % f->cs, len = DIRENT;
    memcpy(ent, t->self, DIRENT);
    wr32(ent + 44, first);
    ent[DIRENT] = 0xFF;               /* the end marker moves down one */
    if (slot == d.used && in + DIRENT < f->cs) {
        len++;
    }
    if (!f->io.write(f->io.opaque,
                     cluster_off(f, d.chain[slot * DIRENT / f->cs]) + in,
                     ent, len) || !f->io.flush(f->io.opaque)) {
        goto out;
    }
    ok = true;
    if (old_first) {
        for (uint32_t i = 0; i < old.n; i++) {
            if (rd32(old.node[i].ent + 44)) {
                free_chain(f, rd32(old.node[i].ent + 44));
            }
        }
        free_chain(f, old_first);
        fat_write(f, was);
    }
out:
    if (!ok) {
        memcpy(f->fat, was, f->fat_len);
    }
    tree_free(&old);
    dir_free(&d);
    dir_free(&kept);
    free(was);
    return ok;
}

/* ---- The library --------------------------------------------------------- */

#define KEEP_VERSIONS 4               /* of each save, the newest among them */

typedef struct Version {
    uint64_t hash;
    uint32_t mtime;
    int64_t seen;                     /* when it was taken, seconds */
} Version;

/* Not a name a folder can have here: saves' names are what the disk says. */
#define DATA "/"                      /* what it keeps in TDATA */

static bool is_save(const char *name)
{
    return name[0] && name[0] != '/';
}

typedef struct Save {
    char title[9];
    char name[43];                    /* "": the title's own files; or DATA */
    Version ver[KEEP_VERSIONS];       /* [0] is the newest */
    int nver;
    bool deleted;                     /* in the game, or the dashboard */
    uint64_t base;                    /* the baseline; 0: not on the disk */
    uint64_t now;                     /* this scan's */
    bool hold;                        /* not all taken: don't write over it */
} Save;

typedef struct Lib {
    char dir[512];
    Save *save;
    int n;
    uint64_t disk_id;
    bool dirty;
    char *fresh[64];                  /* written now, not on storage yet */
    int nfresh;
    uint64_t wrote;                   /* bytes, for the log */
} Lib;

static void save_dir(const Lib *l, const Save *s, char *out, size_t n)
{
    int k = snprintf(out, n, "%s/%s-", l->dir, s->title);
    for (const char *p = s->name; *p && k + 3 < (int)n; p++) {
        k += snprintf(out + k, n - k, "%02x", (uint8_t)*p);
    }
}

static void blob_path(const Lib *l, const Save *s, uint64_t hash,
                      char *out, size_t n)
{
    save_dir(l, s, out, n);
    size_t k = strlen(out);
    snprintf(out + k, n - k, "/%016" PRIx64 ".sav", hash);
}

static Save *lib_save(Lib *l, const char *title, const char *name, bool add)
{
    for (int i = 0; i < l->n; i++) {
        if (!strcasecmp(l->save[i].title, title) &&
            !strcasecmp(l->save[i].name, name)) {
            return &l->save[i];
        }
    }
    Save *v = add ? realloc(l->save, (l->n + 1) * sizeof(Save)) : NULL;
    if (!v) {
        return NULL;
    }
    l->save = v;
    Save *s = &l->save[l->n++];
    memset(s, 0, sizeof(*s));
    snprintf(s->title, sizeof(s->title), "%s", title);
    snprintf(s->name, sizeof(s->name), "%s", name);
    return s;
}

/* One line per save: title, name in hex, deleted, baseline, versions. */
static void lib_load(Lib *l, const char *dir)
{
    char path[600], line[1024];

    memset(l, 0, sizeof(*l));
    snprintf(l->dir, sizeof(l->dir), "%s", dir);
    snprintf(path, sizeof(path), "%s/index", dir);
    FILE *f = fopen(path, "re");
    if (!f) {
        return;
    }
    if (!fgets(line, sizeof(line), f) ||
        sscanf(line, "boxxy-saves 1 %" SCNx64, &l->disk_id) != 1) {
        fclose(f);
        return;
    }
    while (fgets(line, sizeof(line), f)) {
        char title[9], hex[90], name[43] = "";
        int del, at = 0;
        uint64_t base;
        if (sscanf(line, "%8s %88s %d %" SCNx64 "%n", title, hex, &del, &base,
                   &at) != 4 || !at) {
            continue;
        }
        for (int i = 0; hex[0] != '-' && i < 42 && hexval(hex[2 * i]) >= 0 &&
                        hexval(hex[2 * i + 1]) >= 0; i++) {
            name[i] = hexval(hex[2 * i]) << 4 | hexval(hex[2 * i + 1]);
        }
        Save *s = lib_save(l, title, name, true);
        if (!s) {
            break;
        }
        s->deleted = del;
        s->base = base;
        Version v;
        int k;
        const char *p = line + at;
        while (s->nver < KEEP_VERSIONS &&
               sscanf(p, " %" SCNx64 ":%" SCNx32 ":%" SCNd64 "%n",
                      &v.hash, &v.mtime, &v.seen, &k) == 3) {
            s->ver[s->nver++] = v;
            p += k;
        }
    }
    fclose(f);
}

static bool lib_store(Lib *l)
{
    char path[600], tmp[600];

    snprintf(path, sizeof(path), "%s/index", l->dir);
    snprintf(tmp, sizeof(tmp), "%s/index.tmp", l->dir);
    mkdir(l->dir, 0700);
    FILE *f = fopen(tmp, "we");
    if (!f) {
        return false;
    }
    fprintf(f, "boxxy-saves 1 %016" PRIx64 "\n", l->disk_id);
    for (int i = 0; i < l->n; i++) {
        const Save *s = &l->save[i];
        fprintf(f, "%s ", s->title);
        for (const char *p = s->name; *p; p++) {
            fprintf(f, "%02x", (uint8_t)*p);
        }
        fprintf(f, "%s %d %016" PRIx64, s->name[0] ? "" : "-", s->deleted,
                s->base);
        for (int v = 0; v < s->nver; v++) {
            fprintf(f, " %016" PRIx64 ":%08" PRIx32 ":%" PRId64, s->ver[v].hash,
                    s->ver[v].mtime, s->ver[v].seen);
        }
        fputc('\n', f);
    }
    long len = ftell(f);
    bool ok = !ferror(f);
    ok = fclose(f) == 0 && ok && rename(tmp, path) == 0;
    if (ok) {
        l->wrote += len;
    }
    return ok;
}

static void lib_free(Lib *l)
{
    free(l->save);
    l->save = NULL;
}

/* The files are safe from the app being killed as soon as they are written;
 * from power loss once synced, which nobody has to wait for. */
static void *sync_thread(void *opaque)
{
    char **v = opaque;
    for (int i = 0; v[i]; i++) {
        int fd = open(v[i], O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            fsync(fd);
            close(fd);
        }
        free(v[i]);
    }
    free(v);
    return NULL;
}

static void lib_sync(Lib *l)
{
    char **v = l->nfresh ? calloc(l->nfresh + 1, sizeof(*v)) : NULL;
    pthread_t th;
    if (v) {
        memcpy(v, l->fresh, l->nfresh * sizeof(*v));
        if (pthread_create(&th, NULL, sync_thread, v) == 0) {
            pthread_detach(th);
        } else {
            sync_thread(v);
        }
        l->nfresh = 0;
    }
}

/* One file: this header, the folder's entry, then each node and its data. */
typedef struct BlobHead {
    char magic[8];
    uint64_t hash;
    uint64_t bytes;
    uint32_t n, pad;
} BlobHead;

static bool all_zero(const uint8_t *p, size_t n)
{
    return !n || (!p[0] && !memcmp(p, p + 1, n - 1));
}

/* Leaves holes for empty blocks: KOTOR pads each save with 20 MB of zeros. */
static void put_sparse(FILE *f, const uint8_t *p, uint32_t n)
{
    while (n) {
        uint32_t k = 4096 - ftello(f) % 4096;
        k = k < n ? k : n;
        if (k == 4096 && all_zero(p, k)) {
            uint32_t hole = k;
            while (hole + 4096 <= n && all_zero(p + hole, 4096)) {
                hole += 4096;
            }
            k = hole;
            fseeko(f, k, SEEK_CUR);
        } else {
            fwrite(p, k, 1, f);
        }
        p += k;
        n -= k;
    }
}

static bool blob_write(Lib *l, const Save *s, const Tree *t)
{
    char dir[700], path[760], tmp[770];
    struct stat st;

    save_dir(l, s, dir, sizeof(dir));
    mkdir(l->dir, 0700);
    mkdir(dir, 0700);
    blob_path(l, s, t->hash, path, sizeof(path));
    BlobHead h = { "BXSAVE1", t->hash, t->bytes, t->n, 0 };
    off_t want = sizeof(h) + DIRENT + t->n * (4 + DIRENT) + t->bytes;
    if (stat(path, &st) == 0 && st.st_size == want) {
        return true;
    }
    snprintf(tmp, sizeof(tmp), "%s.tmp", path);
    FILE *f = fopen(tmp, "we");
    if (!f) {
        return false;
    }
    fwrite(&h, sizeof(h), 1, f);
    fwrite(t->self, DIRENT, 1, f);
    for (uint32_t i = 0; i < t->n; i++) {
        const Node *n = &t->node[i];
        fwrite(&n->parent, 4, 1, f);
        fwrite(n->ent, DIRENT, 1, f);
        if (n->data) {
            put_sparse(f, n->data, rd32(n->ent + 48));
        }
    }
    bool ok = !ferror(f) && ftello(f) == want && fflush(f) == 0 &&
              ftruncate(fileno(f), want) == 0;
    ok = fclose(f) == 0 && ok && rename(tmp, path) == 0;
    if (!ok) {
        unlink(tmp);
    } else {
        l->wrote += stat(path, &st) == 0 ? st.st_blocks * 512ull : want;
        if (l->nfresh < 64) {
            l->fresh[l->nfresh++] = strdup(path);
        }
    }
    return ok;
}

static bool blob_read(const Lib *l, const Save *s, uint64_t hash, Tree *t)
{
    char path[760];
    BlobHead h;

    memset(t, 0, sizeof(*t));
    blob_path(l, s, hash, path, sizeof(path));
    FILE *f = fopen(path, "re");
    if (!f) {
        return false;
    }
    bool ok = fread(&h, sizeof(h), 1, f) == 1 && !memcmp(h.magic, "BXSAVE1", 8) &&
              h.n <= MAX_NODES && h.bytes <= MAX_SAVE &&
              fread(t->self, DIRENT, 1, f) == 1 && ent_live(t->self) &&
              ent_is_dir(t->self);
    t->node = ok ? calloc(h.n + 1, sizeof(Node)) : NULL;
    ok = ok && t->node;
    for (uint32_t i = 0; ok && i < h.n; i++) {
        Node *n = &t->node[i];
        ok = fread(&n->parent, 4, 1, f) == 1 && fread(n->ent, DIRENT, 1, f) == 1 &&
             n->parent >= -1 && n->parent < (int32_t)i && ent_live(n->ent) &&
             (n->parent < 0 || ent_is_dir(t->node[n->parent].ent));
        uint32_t size = ok && !ent_is_dir(n->ent) ? rd32(n->ent + 48) : 0;
        t->bytes += size;
        if (ok && size) {
            ok = t->bytes <= h.bytes && (n->data = malloc(size)) &&
                 fread(n->data, size, 1, f) == 1;
        }
        t->n = i + 1;
    }
    fclose(f);
    if (ok) {
        tree_seal(t);
        ok = t->hash == hash;
    }
    if (!ok) {
        tree_free(t);
    }
    return ok;
}

/* Makes the save on the disk the library's newest version. */
static bool take(Lib *l, Save *s, const Tree *t, int64_t seen)
{
    char path[760];

    if (!blob_write(l, s, t)) {
        return false;
    }
    int at = 0;
    while (at < s->nver && s->ver[at].hash != t->hash) {
        at++;
    }
    if (at == KEEP_VERSIONS) {
        blob_path(l, s, s->ver[--at].hash, path, sizeof(path));
        unlink(path);
    }
    if (at == s->nver) {
        s->nver++;
    }
    memmove(&s->ver[1], &s->ver[0], at * sizeof(Version));
    s->ver[0] = (Version){ t->hash, t->mtime, seen };
    s->deleted = false;
    l->dirty = true;
    return true;
}

/*
 * Undoing a load takes back the saves made since, too: the newest of each is
 * then the one that was the newest when that load was made.  Noted before
 * every load, in use once it is through.
 */
typedef struct Head {
    char title[9], name[43];
    uint64_t hash;
} Head;

typedef struct Heads {
    Head *v;
    int n;
} Heads;

static Heads g_before, g_undo;

static void heads_note(Heads *h, const Lib *l)
{
    free(h->v);
    h->n = 0;
    h->v = calloc(l->n + 1, sizeof(Head));
    for (int i = 0; h->v && i < l->n; i++) {
        const Save *s = &l->save[i];
        if (s->nver && !s->deleted) {
            Head *e = &h->v[h->n++];
            memcpy(e->title, s->title, sizeof(e->title));
            memcpy(e->name, s->name, sizeof(e->name));
            e->hash = s->ver[0].hash;
        }
    }
}

static bool was_newest(const char *title, const char *name, uint64_t hash)
{
    for (int i = 0; i < g_undo.n; i++) {
        const Head *e = &g_undo.v[i];
        if (e->hash == hash && !strcasecmp(e->title, title) &&
            !strcasecmp(e->name, name)) {
            return true;
        }
    }
    return false;
}

typedef struct Scan {
    bool undo;
    int saves, taken, gone, failed;
    uint64_t bytes;
} Scan;

/* One save on the disk against the library.  after_load: it came with the
 * state just loaded, whatever the baseline says. */
static void look_at(Lib *l, const char *title, const char *name, const Tree *t,
                    bool after_load, int64_t now, Scan *sc)
{
    Save *s = lib_save(l, title, name, true);
    if (!s) {
        sc->failed++;
        return;
    }
    s->now = t->hash;
    sc->saves += is_save(name);
    sc->bytes += t->bytes;
    bool played = !after_load && l->disk_id && s->base != t->hash;
    bool take_it;
    if (sc->undo && was_newest(title, name, t->hash)) {
        take_it = s->deleted || !s->nver || s->ver[0].hash != t->hash;
    } else if (played) {
        take_it = !s->nver || s->ver[0].hash != t->hash || s->deleted;
    } else {
        take_it = !s->deleted &&
                  (!s->nver || (s->ver[0].hash != t->hash &&
                                t->mtime > s->ver[0].mtime));
    }
    if (take_it) {
        if (take(l, s, t, now)) {
            sc->taken += is_save(name);
        } else {
            s->hold = true;
            sc->failed++;
        }
    }
}

static bool valid_title(const uint8_t *e)
{
    if (!ent_live(e) || !ent_is_dir(e) || e[0] != 8) {
        return false;
    }
    for (int i = 0; i < 8; i++) {
        if (hexval(e[2 + i]) < 0) {
            return false;
        }
    }
    return true;
}

static void ent_name(const uint8_t *e, char *out)
{
    memcpy(out, e + 2, e[0]);
    out[e[0]] = 0;
}

static uint32_t find_root(const Fatx *f, const char *name)
{
    Dir root;
    uint32_t c = 0;
    if (dir_read(f, 1, &root)) {
        uint8_t *e = dir_find(&root, name, true);
        c = e ? rd32(e + 44) : 0;
        dir_free(&root);
    }
    return c;
}

/* The data of the titles that have saves. */
static void scan_data(Lib *l, const Fatx *f, bool after_load, int64_t now,
                      Scan *sc)
{
    uint32_t tdata = find_root(f, "TDATA");
    Dir td;

    if (!tdata || !dir_read(f, tdata, &td)) {
        return;
    }
    for (uint32_t i = 0; i < td.used; i++) {
        const uint8_t *e = td.data + i * DIRENT;
        char title[43];
        Tree t;
        if (!valid_title(e)) {
            continue;
        }
        ent_name(e, title);
        if (!lib_save(l, title, "", false)) {
            continue;
        }
        if (tree_read(f, e, &t, NO_DOWNLOADS)) {
            if (t.n) {
                look_at(l, title, DATA, &t, after_load, now, sc);
            }
            tree_free(&t);
        } else {
            Save *s = lib_save(l, title, DATA, false);
            if (s) {
                s->now = s->base;
                s->hold = true;
            }
        }
    }
    dir_free(&td);
}

/* Every save on the disk against the library, then the disk as it is becomes
 * the baseline.  False: the disk could not be read; nothing changed. */
static bool scan(Lib *l, const Fatx *f, uint64_t disk_id, bool after_load,
                 int64_t now, Scan *sc)
{
    uint32_t udata = find_root(f, "UDATA");
    Dir ud;

    if (!udata || !dir_read(f, udata, &ud)) {
        return false;
    }
    if (l->disk_id != disk_id) {
        /* Another image (a restored backup): nothing was played or deleted. */
        l->disk_id = 0;
    }
    for (int i = 0; i < l->n; i++) {
        l->save[i].now = 0;
        l->save[i].hold = false;
    }
    for (uint32_t i = 0; i < ud.used; i++) {
        const uint8_t *te = ud.data + i * DIRENT;
        char title[43], name[43];
        Dir td;
        int saves = 0;
        if (!valid_title(te)) {
            continue;
        }
        ent_name(te, title);
        if (!dir_read(f, rd32(te + 44), &td)) {
            sc->failed++;
            goto unread;
        }
        for (uint32_t k = 0; k < td.used; k++) {
            const uint8_t *e = td.data + k * DIRENT;
            Tree t;
            if (!ent_live(e) || !ent_is_dir(e)) {
                continue;
            }
            saves++;
            ent_name(e, name);
            if (tree_read(f, e, &t, ALL)) {
                look_at(l, title, name, &t, after_load, now, sc);
                tree_free(&t);
            } else {
                /* Being written, or too big: leave what the library has. */
                Save *s = lib_save(l, title, name, false);
                if (s) {
                    s->now = s->base;
                    s->hold = true;
                }
                sc->failed++;
            }
        }
        dir_free(&td);
        if (saves) {
            Tree t;
            if (tree_read(f, te, &t, FILES)) {
                look_at(l, title, "", &t, after_load, now, sc);
                tree_free(&t);
            }
        }
        continue;
unread:
        for (int s = 0; s < l->n; s++) {
            if (!strcasecmp(l->save[s].title, title)) {
                l->save[s].now = l->save[s].base;
                l->save[s].hold = true;
            }
        }
    }
    dir_free(&ud);
    scan_data(l, f, after_load, now, sc);
    for (int i = 0; i < l->n; i++) {
        Save *s = &l->save[i];
        if (!after_load && l->disk_id && s->base && !s->now && is_save(s->name)) {
            s->deleted = true;
            sc->gone++;
        }
        if (s->base != s->now) {
            s->base = s->now;
            l->dirty = true;
        }
    }
    if (l->disk_id != disk_id) {
        l->disk_id = disk_id;
        l->dirty = true;
    }
    return true;
}

/* Puts back every save the disk lacks or has an older version of. */
static int put_back(Lib *l, Fatx *f, int *failed)
{
    int done = 0;
    uint32_t udata = find_root(f, "UDATA");

    for (int i = 0; udata && i < l->n; i++) {
        Save *s = &l->save[i];
        Tree t;
        Dir ud;
        if (!strcmp(s->name, DATA)) {
            uint32_t tdata = s->nver && !s->hold && s->ver[0].hash != s->now
                ? find_root(f, "TDATA") : 0;
            if (!tdata || !blob_read(l, s, s->ver[0].hash, &t)) {
                continue;
            }
            if (folder_put(f, tdata, &t, NO_DOWNLOADS)) {
                s->base = s->now = t.hash;
                l->dirty = true;
            } else {
                (*failed)++;
            }
            tree_free(&t);
            continue;
        }
        if (!s->name[0] || s->deleted || s->hold || !s->nver || s->ver[0].hash == s->now) {
            continue;
        }
        if (!blob_read(l, s, s->ver[0].hash, &t) || !dir_read(f, udata, &ud)) {
            tree_free(&t);
            (*failed)++;
            continue;
        }
        uint8_t *te = dir_find(&ud, s->title, true);
        bool ok = te != NULL;
        if (!te) {
            /* The game has nothing on this disk: its icons and name first. */
            Save *own = lib_save(l, s->title, "", false);
            Tree tt;
            if (own && own->nver && blob_read(l, own, own->ver[0].hash, &tt)) {
                ok = folder_put(f, udata, &tt, ALL);
                if (ok) {
                    own->base = own->now = tt.hash;
                    l->dirty = true;
                }
                tree_free(&tt);
            }
            dir_free(&ud);
            ok = ok && dir_read(f, udata, &ud);
            te = ok ? dir_find(&ud, s->title, true) : NULL;
            ok = te != NULL;
        }
        ok = ok && folder_put(f, rd32(te + 44), &t, ALL);
        if (ok) {
            s->base = s->now = t.hash;
            l->dirty = true;
            done++;
            LOGI("save library: put back %s/%s (%" PRIu64 " KB)", s->title,
                 s->name, t.bytes / 1024);
        } else {
            (*failed)++;
        }
        dir_free(&ud);
        tree_free(&t);
    }
    return done;
}

static double ms_now(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1e3 + ts.tv_nsec / 1e6;
}

bool savelib_run(const char *dir, const SavelibIO *io, uint64_t disk_id,
                 SavelibWhen when)
{
    static const char *const names[] = { "before load", "after load", "start",
                                         "after undo" };
    bool after = when == SAVELIB_AFTER_LOAD || when == SAVELIB_AFTER_UNDO;
    double t0 = ms_now();
    Fatx f;
    Lib l;
    Scan sc = { .undo = when == SAVELIB_AFTER_UNDO };
    int put = 0, failed = 0;

    if (!fatx_open(&f, io)) {
        LOGI("save library: %s: no readable E: partition", names[when]);
        return false;
    }
    lib_load(&l, dir);
    bool ok = scan(&l, &f, disk_id, after, time(NULL), &sc);
    double t1 = ms_now();
    if (when == SAVELIB_BEFORE_LOAD) {
        heads_note(&g_before, &l);
    } else if (after) {
        free(g_undo.v);
        g_undo = g_before;
        g_before = (Heads){ 0 };
    }
    if (ok && when == SAVELIB_START) {
        put = put_back(&l, &f, &failed);
    }
    if (ok && l.dirty) {
        ok = lib_store(&l);
    }
    LOGI("save library: %s: %s, %d saves (%" PRIu64 " KB) | taken %d deleted %d "
         "put back %d failed %d | wrote %" PRIu64 " KB | scan %.1f ms, all %.1f ms",
         names[when], ok ? "ok" : "FAILED", sc.saves, sc.bytes / 1024, sc.taken,
         sc.gone, put, sc.failed + failed, l.wrote / 1024, t1 - t0,
         ms_now() - t0);
    lib_sync(&l);
    lib_free(&l);
    fatx_close(&f);
    return ok;
}

/* ---- In the app ---------------------------------------------------------- */

#ifndef SAVELIB_TEST
static uint64_t g_read, g_written;

static bool io_read(void *opaque, uint64_t off, void *buf, uint32_t len)
{
    g_read += len;
    return blk_pread(opaque, off, len, buf, 0) >= 0;
}

static bool io_write(void *opaque, uint64_t off, const void *buf, uint32_t len)
{
    /* Whole empty blocks of the image (64 KiB) cost a mark, not a write. */
    const uint8_t *p = buf;
    while (len) {
        uint32_t k = 0x10000 - off % 0x10000;
        k = k < len ? k : len;
        bool empty = k == 0x10000 && all_zero(p, k);
        while (len - k >= 0x10000 && (off + k) % 0x10000 == 0 &&
               all_zero(p + k, 0x10000) == empty) {
            k += 0x10000;
        }
        if ((empty ? blk_pwrite_zeroes(opaque, off, k, BDRV_REQ_MAY_UNMAP)
                   : blk_pwrite(opaque, off, k, p, 0)) < 0) {
            return false;
        }
        g_written += empty ? 0 : k;
        off += k;
        p += k;
        len -= k;
    }
    return true;
}

static bool io_flush(void *opaque)
{
    return blk_flush(opaque) >= 0;
}

/* Main loop, BQL held, the console stopped or not started yet. */
void xemu_savelib(const char *hdd_path, SavelibWhen when)
{
    BlockBackend *blk = blk_by_name("ide0-hd0");
    struct stat st;

    if (!blk || !hdd_path || stat(hdd_path, &st) != 0) {
        return;
    }
    SavelibIO io = { io_read, io_write, io_flush, blk };
    g_autofree char *base = g_path_get_dirname(hdd_path);
    g_autofree char *dir = g_build_filename(base, "savelib", NULL);
    g_read = g_written = 0;
    savelib_run(dir, &io, (uint64_t)st.st_ino, when);
    LOGI("save library: disk read %" PRIu64 " KB, written %" PRIu64 " KB",
         g_read / 1024, g_written / 1024);
}
#endif
