/*
 * Geforce NV2A PGRAPH Vulkan Renderer: replacement textures
 *
 * This library is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 2 of the License, or (at your option) any later version.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this library; if not, see <http://www.gnu.org/licenses/>.
 */

#include "qemu/osdep.h"
#include "qemu/host-utils.h"
#include "hw/xbox/nv2a/nv2a_regs.h"
#include "hw/xbox/nv2a/pgraph/swizzle.h"
#include "texture-replace.h"

#define MAX_REPLACEMENTS 256
#define MAX_RECTS 16
#define LEVELS 3

struct TextureReplacement {
    unsigned int color_format, width, height, scale;
    unsigned int bpp; /* of the image; the renderer decodes DXT to RGBA8 */
    size_t game_size; /* bytes of the game's texture */
    uint64_t hash;
    int num_rects;
    int rects[MAX_RECTS][4];
    uint8_t *pixels;
};

static TextureReplacement *replacements;
static int num_replacements;

bool nv2a_add_texture_replacement(unsigned int color_format,
                                  unsigned int width, unsigned int height,
                                  uint64_t hash, unsigned int scale,
                                  const int *rects, int num_rects,
                                  const uint8_t *pixels, size_t size)
{
    unsigned int bpp =
        color_format == NV097_SET_TEXTURE_FORMAT_COLOR_SZ_AY8  ? 1 :
        color_format == NV097_SET_TEXTURE_FORMAT_COLOR_SZ_A8Y8 ? 2 :
        color_format == NV097_SET_TEXTURE_FORMAT_COLOR_L_DXT1_A1R5G5B5 ||
                color_format == NV097_SET_TEXTURE_FORMAT_COLOR_L_DXT23_A8R8G8B8 ?
                                                                  4 : 0;

    if (!bpp || num_replacements == MAX_REPLACEMENTS || num_rects < 0 ||
        num_rects > MAX_RECTS || !is_power_of_2(width) ||
        !is_power_of_2(height) || width > 1024 || height > 1024 ||
        (scale != 2 && scale != 4) || MIN(width, height) < 4 ||
        size != (size_t)width * height * scale * scale * bpp ||
        (bpp == 4 && num_rects)) {
        return false;
    }
    for (int i = 0; i < num_rects; i++) {
        const int *q = &rects[i * 4];
        if (q[0] < 0 || q[1] < 0 || q[2] <= 0 || q[3] <= 0 ||
            q[2] > (int)width - q[0] || q[3] > (int)height - q[1]) {
            return false;
        }
    }

    if (!replacements) {
        replacements = g_new0(TextureReplacement, MAX_REPLACEMENTS);
    }
    TextureReplacement *t = &replacements[num_replacements++];
    *t = (TextureReplacement){
        .color_format = color_format,
        .width = width,
        .height = height,
        .scale = scale,
        .bpp = bpp,
        .game_size =
            color_format == NV097_SET_TEXTURE_FORMAT_COLOR_L_DXT1_A1R5G5B5 ?
                width * height / 2 :
                width * height * (bpp == 4 ? 1 : bpp),
        .hash = hash,
        .num_rects = num_rects,
        .pixels = g_memdup2(pixels, size),
    };
    if (num_rects) {
        memcpy(t->rects, rects, num_rects * sizeof(t->rects[0]));
    }
    return true;
}

const TextureReplacement *
texture_replacement_find(unsigned int color_format, unsigned int width,
                         unsigned int height, const uint8_t *data)
{
    uint64_t hash = 0;
    bool hashed = false;

    for (int i = 0; i < num_replacements; i++) {
        const TextureReplacement *t = &replacements[i];
        if (t->color_format != color_format || t->width != width ||
            t->height != height) {
            continue;
        }
        if (!hashed) {
            hash = 0xcbf29ce484222325ull;
            for (size_t b = 0; b < t->game_size; b++) {
                hash = (hash ^ data[b]) * 0x100000001b3ull;
            }
            hashed = true;
        }
        if (t->hash == hash) {
            return t;
        }
    }
    return NULL;
}

int texture_replacement_levels(const TextureReplacement *t)
{
    return LEVELS;
}

void texture_replacement_size(const TextureReplacement *t,
                              unsigned int *width, unsigned int *height)
{
    *width = t->width * t->scale;
    *height = t->height * t->scale;
}

unsigned int texture_replacement_bytes_per_pixel(const TextureReplacement *t)
{
    return t->bpp;
}

size_t texture_replacement_bytes(const TextureReplacement *t)
{
    size_t size = 0;
    for (int l = 0; l < LEVELS; l++) {
        size += (size_t)((t->width * t->scale) >> l) *
                ((t->height * t->scale) >> l) * t->bpp;
    }
    return size;
}

/* The game's own image, enlarged as the GPU would when filtering it. */
static void enlarge(const TextureReplacement *t, const uint8_t *in,
                    uint8_t *out)
{
    const int s = t->scale, bpp = t->bpp;
    const int w = t->width, h = t->height;

    for (int y = 0; y < h * s; y++) {
        /* Position in 1/(2s) texels, from the first texel's middle. */
        int v = MAX(2 * y + 1 - s, 0);
        int y0 = v / (2 * s), fy = v % (2 * s), y1 = MIN(y0 + 1, h - 1);
        for (int x = 0; x < w * s; x++) {
            int u = MAX(2 * x + 1 - s, 0);
            int x0 = u / (2 * s), fx = u % (2 * s), x1 = MIN(x0 + 1, w - 1);
            for (int c = 0; c < bpp; c++) {
                int top = in[(y0 * w + x0) * bpp + c] * (2 * s - fx) +
                          in[(y0 * w + x1) * bpp + c] * fx;
                int bottom = in[(y1 * w + x0) * bpp + c] * (2 * s - fx) +
                             in[(y1 * w + x1) * bpp + c] * fx;
                *out++ = (top * (2 * s - fy) + bottom * fy + 2 * s * s) /
                         (4 * s * s);
            }
        }
    }
}

void texture_replacement_build(const TextureReplacement *t,
                               const uint8_t *data, uint8_t *out)
{
    const int bpp = t->bpp;
    unsigned int w = t->width * t->scale, h = t->height * t->scale;

    if (!t->num_rects) {
        memcpy(out, t->pixels, (size_t)w * h * bpp);
    } else {
        g_autofree uint8_t *own = g_malloc((size_t)t->width * t->height * bpp);
        unswizzle_rect(data, t->width, t->height, own, t->width * bpp, bpp);
        enlarge(t, own, out);
        for (int i = 0; i < t->num_rects; i++) {
            const int *q = t->rects[i];
            for (int y = q[1] * t->scale; y < (q[1] + q[3]) * t->scale; y++) {
                size_t at = ((size_t)y * w + q[0] * t->scale) * bpp;
                memcpy(out + at, t->pixels + at, q[2] * t->scale * bpp);
            }
        }
    }

    /* Smaller levels, for when the game is drawn at less than scale times. */
    for (int l = 1; l < LEVELS; l++) {
        const uint8_t *in = out;
        size_t row = w * bpp;
        out += row * h;
        w /= 2;
        h /= 2;
        for (unsigned int y = 0; y < h; y++) {
            for (unsigned int x = 0; x < w * bpp; x++) {
                const uint8_t *p =
                    in + 2 * y * row + (x / bpp) * 2 * bpp + x % bpp;
                out[y * w * bpp + x] =
                    (p[0] + p[bpp] + p[row] + p[row + bpp] + 2) / 4;
            }
        }
    }
}
