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

#ifndef HW_XBOX_NV2A_PGRAPH_VK_TEXTURE_REPLACE_H
#define HW_XBOX_NV2A_PGRAPH_VK_TEXTURE_REPLACE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/*
 * A larger image for one of a game's textures, known by its size, format and
 * contents.  Only these 2D formats: AY8 (one channel), A8Y8 (luminance, alpha)
 * and DXT1 and DXT3 (red, green, blue, alpha; without rects).  Or, instead of
 * an image, the texture itself redrawn four times as large with sharp edges:
 * AY8 and A8Y8, swizzled or linear, and linear A8R8G8B8 and A4R4G4B4.
 */
typedef struct TextureReplacement TextureReplacement;

/*
 * Add one, before emulation starts; there is no lock, as the table does not
 * change afterwards.  hash is FNV-1a (64 bit) of the texture's largest level as
 * the game stores it.  pixels has (width * scale) * (height * scale) texels.
 * rects (x, y, width, height, in the original's texels) says which parts of it
 * to use; the others stay the game's own, enlarged.  None: all of it.
 */
bool nv2a_add_texture_replacement(unsigned int color_format,
                                  unsigned int width, unsigned int height,
                                  uint64_t hash, unsigned int scale,
                                  const int *rects, int num_rects,
                                  const uint8_t *pixels, size_t size);

/*
 * Add a texture to sharpen; as above.  Rows of a linear one are hashed without
 * what pads them.  Hash 0: whatever it holds, for one that the game adds to as
 * it goes, such as its letters.  marks: its first channel (blue, or luminance) says when
 * each mark in it goes out, so a mark's value is carried past its edges.
 */
bool nv2a_add_texture_sharpening(unsigned int color_format, unsigned int width,
                                 unsigned int height, uint64_t hash,
                                 bool marks);

/* The replacement for a texture, or NULL.  Reads data only if there is one of
 * that size and format.  pitch is for the linear formats only. */
const TextureReplacement *
texture_replacement_find(unsigned int color_format, unsigned int width,
                         unsigned int height, unsigned int pitch,
                         const uint8_t *data);

/* Mip levels its image has, and the width and height of the largest. */
int texture_replacement_levels(const TextureReplacement *t);
void texture_replacement_size(const TextureReplacement *t,
                              unsigned int *width, unsigned int *height);

/* Its image has 8 bits a channel, for the format's 4: R8G8B8A8. */
bool texture_replacement_is_unpacked(const TextureReplacement *t);

/* How many texels the largest has for one of the game's, each way. */
unsigned int texture_replacement_scale(const TextureReplacement *t);

/* Bytes that all its levels take, end to end, largest first. */
size_t texture_replacement_bytes(const TextureReplacement *t);
unsigned int texture_replacement_bytes_per_pixel(const TextureReplacement *t);

/* Write them all to out; data is the game's texture, as it stores it. */
void texture_replacement_build(const TextureReplacement *t,
                               const uint8_t *data, unsigned int pitch,
                               uint8_t *out);

#endif
