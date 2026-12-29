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

#include <math.h>
#include "qemu/host-utils.h"
#include "hw/xbox/nv2a/nv2a_regs.h"
#include "hw/xbox/nv2a/pgraph/swizzle.h"
#include "texture-replace.h"

#define MAX_REPLACEMENTS 512
#define MAX_RECTS 16
#define LEVELS 3
#define SHARPEN 4 /* times the size */

struct TextureReplacement {
    unsigned int color_format, width, height, scale;
    unsigned int bpp; /* of the image; the renderer decodes DXT to RGBA8 */
    size_t game_size; /* bytes of the game's texture */
    uint64_t hash;
    int num_rects;
    int rects[MAX_RECTS][4];
    uint8_t *pixels; /* NULL: the game's own, sharpened */
    bool marks;
    /* With any contents (hash 0): what was sharpened last, and the result. */
    uint8_t *last, *last_out;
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

/* Rows of texels one after the other, pitch bytes apart. */
static bool is_linear(unsigned int color_format)
{
    return color_format == NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A8R8G8B8 ||
           color_format == NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A4R4G4B4 ||
           color_format == NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A8Y8 ||
           color_format == NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_AY8;
}

bool nv2a_add_texture_sharpening(unsigned int color_format, unsigned int width,
                                 unsigned int height, uint64_t hash,
                                 bool marks)
{
    bool linear = is_linear(color_format);
    unsigned int bpp = 0;

    switch (color_format) {
    case NV097_SET_TEXTURE_FORMAT_COLOR_SZ_AY8:
    case NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_AY8:
        bpp = 1;
        break;
    case NV097_SET_TEXTURE_FORMAT_COLOR_SZ_A8Y8:
    case NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A8Y8:
        bpp = 2;
        break;
    case NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A8R8G8B8:
    case NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A4R4G4B4:
        bpp = 4;
        break;
    }
    bool packed =
        color_format == NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A4R4G4B4;

    if (!bpp || num_replacements == MAX_REPLACEMENTS || !width || !height ||
        width > 512 || height > 512 ||
        (!linear && (!is_power_of_2(width) || !is_power_of_2(height))) ||
        (marks && bpp == 1)) {
        return false;
    }
    if (!replacements) {
        replacements = g_new0(TextureReplacement, MAX_REPLACEMENTS);
    }
    replacements[num_replacements++] = (TextureReplacement){
        .color_format = color_format,
        .width = width,
        .height = height,
        .scale = SHARPEN,
        .bpp = bpp,
        .game_size = (size_t)width * height * (packed ? 2 : bpp),
        .hash = hash,
        .marks = marks,
    };
    return true;
}

const TextureReplacement *
texture_replacement_find(unsigned int color_format, unsigned int width,
                         unsigned int height, unsigned int pitch,
                         const uint8_t *data)
{
    uint64_t hash = 0;
    bool hashed = false;

    for (int i = 0; i < num_replacements; i++) {
        const TextureReplacement *t = &replacements[i];
        if (t->color_format != color_format || t->width != width ||
            t->height != height) {
            continue;
        }
        if (!t->hash) {
            return t;
        }
        if (!hashed) {
            hash = 0xcbf29ce484222325ull;
            size_t row = is_linear(color_format) ? t->game_size / height :
                                                 t->game_size;
            for (size_t at = 0, y = 0; at < t->game_size; at += row, y++) {
                const uint8_t *in = data + y * pitch;
                for (size_t b = 0; b < row; b++) {
                    hash = (hash ^ in[b]) * 0x100000001b3ull;
                }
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

bool texture_replacement_is_unpacked(const TextureReplacement *t)
{
    return t->color_format ==
           NV097_SET_TEXTURE_FORMAT_COLOR_LU_IMAGE_A4R4G4B4;
}

unsigned int texture_replacement_scale(const TextureReplacement *t)
{
    return t->scale;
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

/*
 * The game's own image, enlarged with sharp edges.  A smooth curve through the
 * texels (a quadratic B-spline) says how far each point is between the darkest
 * and the brightest texels around it; where those differ enough to be an edge
 * and not a gradient, that is made steeper, until the change from one to the
 * other takes about one of the new texels.
 *
 * That knows only two levels.  By a flat area that lies between the two (a
 * panel's body, its outline brighter and what is around it darker) each point
 * takes instead the value that most of what is near it has.
 */
static void sharpen(const uint8_t *in, int w, int h, int bpp, bool marks,
                    uint8_t *out)
{
    enum { LO, HI, SPLINE_LO, SPLINE_HI, SPLINE, NUM };
    enum { POINTS = SHARPEN * SHARPEN }; /* new texels for each */
    const float gradient = 44, edge = 58; /* differences that are surely each */
    static const float middle[3] = { 0.125f, 0.75f, 0.125f };
    float weight[9][POINTS]; /* of the texels around, in each point */
    g_autofree float(*m)[NUM] = g_malloc((size_t)w * h * sizeof(*m));
    g_autofree bool *between = g_malloc((size_t)w * h);

    for (int i = 0; i < POINTS; i++) {
        float along[2][3];
        for (int k = 0; k < 2; k++) {
            float u = ((k ? i % SHARPEN : i / SHARPEN) + 0.5f) / SHARPEN - 0.5f;
            along[k][0] = 0.5f * (0.5f - u) * (0.5f - u);
            along[k][1] = 0.75f - u * u;
            along[k][2] = 0.5f * (0.5f + u) * (0.5f + u);
        }
        for (int n = 0; n < 9; n++) {
            weight[n][i] = along[0][n / 3] * along[1][n % 3];
        }
    }

    for (int c = 0; c < bpp; c++) {
#define NEAR(n) (CLAMP(y + (n) / 3 - 1, 0, h - 1) * w + \
                 CLAMP(x + (n) % 3 - 1, 0, w - 1))
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int n = 0; n < 9; n++) {
                    s += middle[n / 3] * middle[n % 3] * in[NEAR(n) * bpp + c];
                }
                m[y * w + x][SPLINE] = s;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float *q = m[y * w + x];
                q[LO] = q[SPLINE_LO] = 255;
                q[HI] = q[SPLINE_HI] = 0;
                for (int n = 0; n < 9; n++) {
                    float v = in[NEAR(n) * bpp + c], s = m[NEAR(n)][SPLINE];
                    q[LO] = MIN(q[LO], v);
                    q[HI] = MAX(q[HI], v);
                    q[SPLINE_LO] = MIN(q[SPLINE_LO], s);
                    q[SPLINE_HI] = MAX(q[SPLINE_HI], s);
                }
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = in[(y * w + x) * bpp + c], same = 0;
                bool brighter = false, darker = false;
                for (int n = 0; n < 9; n++) {
                    same += abs(in[NEAR(n) * bpp + c] - v) <= 4;
                }
                for (int n = 0; n < 25; n++) {
                    int near = in[(CLAMP(y + n / 5 - 2, 0, h - 1) * w +
                                   CLAMP(x + n % 5 - 2, 0, w - 1)) * bpp + c];
                    brighter |= near > v + 40;
                    darker |= near < v - 40;
                }
                between[y * w + x] = same >= 4 && brighter && darker;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float v[9], q[4][9];
                bool flat = true, levels = false;
                for (int n = 0; n < 9; n++) {
                    int at = NEAR(n);
                    v[n] = in[at * bpp + c];
                    for (int j = 0; j < 4; j++) {
                        q[j][n] = m[at][j];
                    }
                    flat &= q[LO][n] == q[HI][n];
                    levels |= between[at];
                }
                uint8_t *to = out + ((size_t)y * w * SHARPEN + x) *
                                        SHARPEN * bpp + c;
                const size_t row = (size_t)w * SHARPEN * bpp;
                if (flat) {
                    for (int i = 0; i < POINTS; i++) {
                        to[i / SHARPEN * row + i % SHARPEN * bpp] = v[4];
                    }
                    continue;
                }

                float r[POINTS] = { 0 }, e[4][POINTS] = { 0 };
                for (int n = 0; n < 9; n++) {
                    for (int i = 0; i < POINTS; i++) {
                        r[i] += weight[n][i] * v[n];
                    }
                    for (int j = 0; j < 4; j++) {
                        for (int i = 0; i < POINTS; i++) {
                            e[j][i] += weight[n][i] * q[j][n];
                        }
                    }
                }
                for (int i = 0; i < POINTS; i++) {
                    float d = e[HI][i] - e[LO][i];
                    float at = (r[i] - e[SPLINE_LO][i]) /
                               MAX(e[SPLINE_HI][i] - e[SPLINE_LO][i], 1.0f);
                    /* A little under half, or thin lines grow. */
                    at = CLAMP((at - 0.53f) * 2.6f + 0.5f, 0.0f, 1.0f);
                    at = at * at * (3 - 2 * at);
                    r[i] += (e[LO][i] + at * d - r[i]) *
                            CLAMP((d - gradient) / (edge - gradient), 0.0f,
                                  1.0f);
                }
                if (levels) {
                    /* How alike the texels are, two by two. */
                    float like[9][9];
                    for (int n = 0; n < 9; n++) {
                        for (int j = 0; j < 9; j++) {
                            like[n][j] = MAX(1 - fabsf(v[j] - v[n]) / 32, 0.0f);
                        }
                    }
                    float sum[POINTS] = { 0 }, votes[POINTS] = { 0 };
                    float part[POINTS] = { 0 };
                    for (int n = 0; n < 9; n++) {
                        float g[POINTS] = { 0 };
                        for (int j = 0; j < 9; j++) {
                            for (int i = 0; i < POINTS; i++) {
                                g[i] += like[n][j] * weight[j][i];
                            }
                        }
                        float is = between[NEAR(n)];
                        for (int i = 0; i < POINTS; i++) {
                            float vote = g[i] * g[i] * g[i];
                            vote = vote * vote * weight[n][i];
                            sum[i] += vote * v[n];
                            votes[i] += vote;
                            part[i] += weight[n][i] * is;
                        }
                    }
                    for (int i = 0; i < POINTS; i++) {
                        r[i] += (sum[i] / votes[i] - r[i]) *
                                MIN(part[i] * 3, 1.0f);
                    }
                }
                for (int i = 0; i < POINTS; i++) {
                    to[i / SHARPEN * row + i % SHARPEN * bpp] =
                        CLAMP(r[i] + 0.5f, 0.0f, 255.0f);
                }
            }
        }
#undef NEAR
    }

    if (!marks) {
        return;
    }
    /* Each mark's value, as far as halfway to the next. */
    const int reach = 5;
    for (int y = 0; y < h * SHARPEN; y++) {
        for (int x = 0; x < w * SHARPEN; x++) {
            int cx = x / SHARPEN, cy = y / SHARPEN, best = INT_MAX, value = 0;
            for (int j = MAX(cy - reach, 0); j <= MIN(cy + reach, h - 1); j++) {
                for (int i = MAX(cx - reach, 0); i <= MIN(cx + reach, w - 1);
                     i++) {
                    const uint8_t *p = &in[(j * w + i) * bpp];
                    int dx = 2 * x + 1 - (2 * i + 1) * SHARPEN;
                    int dy = 2 * y + 1 - (2 * j + 1) * SHARPEN;
                    if (p[0] && p[bpp - 1] && dx * dx + dy * dy < best) {
                        best = dx * dx + dy * dy;
                        value = p[0];
                    }
                }
            }
            out[((size_t)y * w * SHARPEN + x) * bpp] = value;
        }
    }
}

/*
 * The smaller levels, after the largest at out, for when the game is drawn at
 * less than scale times: what comes from its rows first to end of the texture
 * (whole tiles, or all of it).
 */
static void shrink(const TextureReplacement *t, uint8_t *out, unsigned int first,
                   unsigned int end)
{
    const int bpp = t->bpp;
    unsigned int w = t->width * t->scale, h = t->height * t->scale;

    first *= t->scale;
    end *= t->scale;
    for (int l = 1; l < LEVELS; l++) {
        const uint8_t *in = out;
        size_t row = w * bpp;
        out += row * h;
        w /= 2;
        h /= 2;
        first /= 2;
        end /= 2;
        for (unsigned int y = first; y < end; y++) {
            for (unsigned int x = 0; x < w * bpp; x++) {
                const uint8_t *p =
                    in + 2 * y * row + (x / bpp) * 2 * bpp + x % bpp;
                out[y * w * bpp + x] =
                    (p[0] + p[bpp] + p[row] + p[row + bpp] + 2) / 4;
            }
        }
    }
}

/*
 * sharpen() and shrink() for a texture that the game adds to as it goes (the letters it has
 * needed so far): only where it differs from the last time, in tiles.
 */
static void sharpen_changes(TextureReplacement *t, const uint8_t *in,
                            uint8_t *out)
{
    enum { TILE = 32, MARGIN = 4 }; /* a texel's effect ends within MARGIN */
    const int w = t->width, h = t->height, bpp = t->bpp;
    const size_t size = (size_t)w * h * bpp, out_row = w * SHARPEN * bpp;
    bool first = !t->last;

    if (first) {
        t->last = g_malloc(size);
        t->last_out = g_malloc(texture_replacement_bytes(t));
    }
    g_autofree uint8_t *part = g_malloc((TILE + 2 * MARGIN) *
                                        (TILE + 2 * MARGIN) * bpp);
    g_autofree uint8_t *sharp = g_malloc((TILE + 2 * MARGIN) * SHARPEN *
                                         (TILE + 2 * MARGIN) * SHARPEN * bpp);
    for (int y = 0; y < h; y += TILE) {
        bool row_changed = false;
        for (int x = 0; x < w; x += TILE) {
            int x0 = MAX(x - MARGIN, 0), x1 = MIN(x + TILE + MARGIN, w);
            int y0 = MAX(y - MARGIN, 0), y1 = MIN(y + TILE + MARGIN, h);
            size_t row = (x1 - x0) * bpp;
            bool changed = first;
            for (int j = y0; j < y1; j++) {
                size_t at = ((size_t)j * w + x0) * bpp;
                changed = changed || memcmp(in + at, t->last + at, row);
                memcpy(part + (j - y0) * row, in + at, row);
            }
            if (!changed) {
                continue;
            }
            row_changed = true;
            sharpen(part, x1 - x0, y1 - y0, bpp, t->marks, sharp);
            size_t tile_row = (MIN(x + TILE, w) - x) * SHARPEN * bpp;
            for (int j = y * SHARPEN; j < MIN(y + TILE, h) * SHARPEN; j++) {
                memcpy(t->last_out + j * out_row + x * SHARPEN * bpp,
                       sharp + (j - y0 * SHARPEN) * row * SHARPEN +
                           (x - x0) * SHARPEN * bpp,
                       tile_row);
            }
        }
        if (row_changed) {
            shrink(t, t->last_out, y, MIN(y + TILE, h));
        }
    }
    memcpy(t->last, in, size);
    memcpy(out, t->last_out, texture_replacement_bytes(t));
}

void texture_replacement_build(const TextureReplacement *t,
                               const uint8_t *data, unsigned int pitch,
                               uint8_t *out)
{
    const int bpp = t->bpp;
    unsigned int w = t->width * t->scale, h = t->height * t->scale;

    if (!t->pixels) {
        const size_t row = t->width * bpp;
        g_autofree uint8_t *own = g_malloc(row * t->height);
        if (texture_replacement_is_unpacked(t)) {
            /* To bytes, in the order of the view's components. */
            for (int y = 0; y < t->height; y++) {
                const uint8_t *p = data + (size_t)y * pitch;
                uint8_t *q = own + y * row;
                for (int x = 0; x < t->width; x++, p += 2, q += 4) {
                    q[0] = (p[0] >> 4) * 17;
                    q[1] = (p[1] & 15) * 17;
                    q[2] = (p[1] >> 4) * 17;
                    q[3] = (p[0] & 15) * 17;
                }
            }
        } else if (is_linear(t->color_format)) {
            for (int y = 0; y < t->height; y++) {
                memcpy(own + y * row, data + (size_t)y * pitch, row);
            }
        } else {
            unswizzle_rect(data, t->width, t->height, own, row, bpp);
        }
        if (t->hash) {
            sharpen(own, t->width, t->height, bpp, t->marks, out);
        } else {
            sharpen_changes((TextureReplacement *)t, own, out);
            return;
        }
    } else if (!t->num_rects) {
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

    shrink(t, out, 0, t->height);
}
