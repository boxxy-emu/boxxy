/*
 * Geforce NV2A PGRAPH Vulkan Renderer -- shader preparation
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

/*
 * The SPIR-V cache and the driver's pipeline cache both start over when what
 * produced them changes: an update that touches the shader generators, another
 * driver, another internal resolution.  Every shader was then compiled again
 * in the middle of play.
 *
 * So each game also keeps "recipes": the NV2A state behind every shader and
 * pipeline it has used, which none of those changes invalidate.  At launch,
 * before the console starts (g_pgraph_prepare_hold), recipes the caches may
 * not cover are built again on worker threads.  That only fills the two disk
 * caches -- nothing here touches the live renderer -- so it can also simply
 * carry on behind the game when the player skips it.
 *
 * Recipes are text, one per line, every setting under its own name and zeros
 * left out.  A setting added later reads as zero from an older recipe and one
 * that was removed is ignored, so an update never throws the list away; at
 * worst a recipe is a little off and one shader is compiled for nothing.  If
 * a setting's meaning changes, give it a new name here.
 *
 * They contain the game's own vertex programs: they stay on the device.
 */

#include "qemu/osdep.h"
#include "qemu/fast-hash.h"
#include "qemu/atomic.h"
#include "qemu/thread.h"
#include "ui/xemu-settings.h"
#include "renderer.h"

#if defined(__ANDROID__) || defined(ANDROID)
#include <sys/syscall.h>
#endif

#define RECIPE_HEADER "boxxy-shader-recipes 1\n"
#define MAX_RECIPES 16384           /* lines; a runaway game stops recording */
#define MAX_CRASHES 3
#define COMPILED_US 2000            /* as PIPELINE_COMPILED_THRESHOLD_US */

/* Everything of a PipelineKey that decides the pipeline, apart from the
 * shader state.  All uint32_t, so there is no padding. */
typedef struct PipeRecipe {
    uint32_t color_format;          /* VkFormat, 0 = no colour surface */
    uint32_t zeta;                  /* NV097 zeta format, 0 = none: which
                                     * VkFormat it is depends on the driver */
    uint32_t blend, control_0, control_1, control_2, setupraster;
    uint32_t num_bindings, num_attributes;
    uint32_t bindings[NV2A_VERTEXSHADER_ATTRIBUTES][3];
    uint32_t attributes[NV2A_VERTEXSHADER_ATTRIBUTES][4];
} PipeRecipe;

QEMU_BUILD_BUG_ON(sizeof(VkVertexInputBindingDescription) != 12);
QEMU_BUILD_BUG_ON(sizeof(VkVertexInputAttributeDescription) != 16);

typedef struct Field {
    const char *name;
    uint32_t offset, size, count;
} Field;

#define FIELD_AS(type, path, elem, as)                              \
    { as, offsetof(type, path), sizeof(((type *)0)->elem),          \
      sizeof(((type *)0)->path) / sizeof(((type *)0)->elem) }
#define S1(path) FIELD_AS(ShaderState, path, path, #path)
#define SA(path) FIELD_AS(ShaderState, path, path[0], #path)
#define SAA(path) FIELD_AS(ShaderState, path, path[0][0], #path)
#define P1(path) FIELD_AS(PipeRecipe, path, path, #path)
#define PAA(path) FIELD_AS(PipeRecipe, path, path[0][0], #path)

/* Every member of ShaderState, except what is not the game's:
 * vsh.surface_scale_factor is a setting and geom.tri_rot0/1 the driver's.
 * load_recipes() fills those in with the current ones. */
static const Field shader_fields[] = {
    S1(vsh.compressed_attrs), S1(vsh.uniform_attrs), S1(vsh.swizzle_attrs),
    S1(vsh.fog_enable), S1(vsh.fog_mode),
    S1(vsh.specular_enable), S1(vsh.separate_specular),
    S1(vsh.ignore_specular_alpha),
    S1(vsh.point_params_enable), S1(vsh.point_size), SA(vsh.point_params),
    S1(vsh.smooth_shading), S1(vsh.z_perspective), S1(vsh.is_fixed_function),
    S1(vsh.fixed_function.normalization),
    SA(vsh.fixed_function.texture_matrix_enable),
    SAA(vsh.fixed_function.texgen),
    S1(vsh.fixed_function.foggen), S1(vsh.fixed_function.skinning),
    S1(vsh.fixed_function.lighting), S1(vsh.fixed_function.light_two_side),
    SA(vsh.fixed_function.light),
    S1(vsh.fixed_function.emission_src), S1(vsh.fixed_function.ambient_src),
    S1(vsh.fixed_function.diffuse_src), S1(vsh.fixed_function.specular_src),
    S1(vsh.fixed_function.back_emission_src),
    S1(vsh.fixed_function.back_ambient_src),
    S1(vsh.fixed_function.back_diffuse_src),
    S1(vsh.fixed_function.back_specular_src),
    S1(vsh.fixed_function.local_eye),
    S1(vsh.fixed_function.texgen_infinite_viewer),
    SAA(vsh.programmable.program_data), S1(vsh.programmable.program_length),

    S1(geom.primitive_mode), S1(geom.polygon_front_mode),
    S1(geom.polygon_back_mode), S1(geom.smooth_shading),
    S1(geom.first_vertex_is_provoking), S1(geom.z_perspective),

    S1(psh.combiner_control), S1(psh.shader_stage_program),
    S1(psh.other_stage_input), S1(psh.final_inputs_0), S1(psh.final_inputs_1),
    SA(psh.rgb_inputs), SA(psh.rgb_outputs),
    SA(psh.alpha_inputs), SA(psh.alpha_outputs),
    S1(psh.point_sprite), S1(psh.light_two_side),
    SA(psh.rect_tex), SA(psh.snorm_tex), SAA(psh.compare_mode),
    SA(psh.alphakill), SA(psh.colorkey_mode), SA(psh.conv_tex),
    SA(psh.tex_x8y24), SA(psh.dim_tex), SA(psh.tex_cubemap),
    SAA(psh.border_logical_size), SAA(psh.border_inv_real_size),
    SA(psh.shadow_map), S1(psh.shadow_depth_func),
    S1(psh.alpha_test), S1(psh.alpha_func), S1(psh.window_clip_exclusive),
    S1(psh.smooth_shading), S1(psh.depth_clipping), S1(psh.z_perspective),
    S1(psh.surface_zeta_format), S1(psh.depth_format),
};

/* Added, removed or resized a member of ShaderState?  Update shader_fields,
 * then these. */
QEMU_BUILD_BUG_ON(sizeof(VshState) != 2392);
QEMU_BUILD_BUG_ON(sizeof(GeomState) != 20);
QEMU_BUILD_BUG_ON(sizeof(PshState) != 360);

static const Field pipe_fields[] = {
    P1(color_format), P1(zeta), P1(blend), P1(control_0), P1(control_1),
    P1(control_2), P1(setupraster), P1(num_bindings), P1(num_attributes),
    PAA(bindings), PAA(attributes),
};

typedef struct Recipe {
    uint64_t shader;                /* id of its ShaderState line */
    PipeRecipe pipe;
} Recipe;

/* Set before emulation starts. */
static char *cfg_game, *cfg_build;
static unsigned int cfg_scale;

/* Read by the UI. */
int g_vk_prepare_done, g_vk_prepare_total;

static struct {
    /* Recording: the pfifo thread hands over copies, one thread writes. */
    GThreadPool *writer;
    GHashTable *known;              /* text hash of every line in the file */
    char *path;
    bool newline_first;             /* a killed write left half a line */

    /* Preparation */
    QemuThread thread;
    bool thread_started;
    int skip, cancel;
    PGRAPHVkState *r;
    unsigned int scale;
    GHashTable *shaders;            /* id -> ShaderState */
    GArray *recipes;                /* Recipe */
    char *fingerprint;

    int phase;                      /* 0 modules, 1 pipelines */
    GPtrArray *module_keys;         /* ShaderModuleCacheKey, unique */
    VkShaderModule *modules;        /* parallel to module_keys */
    int (*recipe_modules)[3];       /* index into modules, -1 = none */
    VkRenderPass *recipe_passes;
    GThreadPool *pool;
    QemuMutex lock;
    QemuCond cond;
    int left;
    int compiled_modules, compiled_pipelines;
    int saved;                      /* the cache file has those pipelines */
} P;

/* surface_scale: the one the game will run at. */
void pgraph_vk_prepare_config(const char *game, const char *build,
                              unsigned int surface_scale)
{
    cfg_scale = surface_scale;
    g_free(cfg_game);
    g_free(cfg_build);
    cfg_game = g_strdup(game);
    cfg_build = g_strdup(build);
    qatomic_set(&g_pgraph_prepare_hold, 1);
}

void pgraph_vk_prepare_skip(void)
{
    qatomic_set(&P.skip, 1);
    qatomic_set(&g_pgraph_prepare_hold, 0);
}

/* The app is exiting: whatever is unfinished is not a crash. */
void pgraph_vk_prepare_leaving(void)
{
    if (P.thread_started) {
        g_autofree char *guard = g_strdup_printf("%s.running", P.path);
        unlink(guard);
    }
}

/* Pipelines were compiled that are not in the cache file yet. */
bool pgraph_vk_prepare_unsaved(void)
{
    return qatomic_read(&P.compiled_pipelines) > 0 && !qatomic_read(&P.saved);
}

/* ---- Text form ---------------------------------------------------------- */

static uint32_t load_elem(const char *p, uint32_t size)
{
    uint32_t v = 0;
    memcpy(&v, p, size);            /* little-endian hosts, as elsewhere */
    return v;
}

static void write_fields(GString *s, const Field *f, int n, const void *obj)
{
    for (int i = 0; i < n; i++) {
        const char *p = (const char *)obj + f[i].offset;
        int last = f[i].count - 1;
        while (last >= 0 && !load_elem(p + last * f[i].size, f[i].size)) {
            last--;
        }
        for (int j = 0; j <= last; j++) {
            if (j) {
                g_string_append_c(s, ',');
            } else {
                g_string_append_printf(s, " %s=", f[i].name);
            }
            g_string_append_printf(s, "%x",
                                   load_elem(p + j * f[i].size, f[i].size));
        }
    }
}

static GHashTable *field_table(const Field *f, int n)
{
    GHashTable *t = g_hash_table_new(g_str_hash, g_str_equal);
    for (int i = 0; i < n; i++) {
        g_hash_table_insert(t, (gpointer)f[i].name, (gpointer)&f[i]);
    }
    return t;
}

/* s: " name=1,2 name=3"; modified.  Unknown names are skipped. */
static void read_fields(char *s, GHashTable *table, void *obj)
{
    char *save = NULL;
    for (char *tok = strtok_r(s, " ", &save); tok;
         tok = strtok_r(NULL, " ", &save)) {
        char *eq = strchr(tok, '=');
        if (!eq) {
            continue;
        }
        *eq = '\0';
        const Field *f = g_hash_table_lookup(table, tok);
        char *v = eq + 1;
        for (uint32_t j = 0; f && j < f->count; j++) {
            char *end;
            uint32_t x = strtoul(v, &end, 16);
            memcpy((char *)obj + f->offset + j * f->size, &x, f->size);
            if (*end != ',') {
                break;
            }
            v = end + 1;
        }
    }
}

static uint64_t text_hash(const char *s, size_t len)
{
    return fast_hash((const uint8_t *)s, len);
}

/* Not fast_hash, which upstream may change: this one is in the files. */
static uint32_t line_check(const char *s, size_t len)
{
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < len; i++) {
        h = (h ^ (uint8_t)s[i]) * 16777619u;
    }
    return h;
}

/* ---- Recording ---------------------------------------------------------- */

typedef struct Note {
    ShaderState state;
    PipeRecipe pipe;
} Note;

static void append_line(GString *out, GString *line)
{
    g_string_append_len(out, line->str, line->len);
    g_string_append_printf(out, " *%08x\n", line_check(line->str, line->len));
}

static bool add_known(uint64_t hash)
{
    return g_hash_table_add(P.known, g_memdup2(&hash, sizeof(hash)));
}

static void writer_func(gpointer data, gpointer user_data)
{
    g_autofree Note *n = data;

    if (g_hash_table_size(P.known) >= MAX_RECIPES) {
        return;
    }

    g_autoptr(GString) fields = g_string_new(NULL);
    g_autoptr(GString) line = g_string_new(NULL);
    g_autoptr(GString) out = g_string_new(NULL);

    write_fields(fields, shader_fields, ARRAY_SIZE(shader_fields), &n->state);
    uint64_t id = text_hash(fields->str, fields->len);
    if (add_known(id)) {
        /* A member missing from the table would prepare the wrong shader. */
        static bool told;
        if (!told) {
            GHashTable *t = field_table(shader_fields,
                                        ARRAY_SIZE(shader_fields));
            g_autofree char *copy = g_strdup(fields->str);
            g_autofree ShaderState *back = g_new0(ShaderState, 1);
            read_fields(copy, t, back);
            g_hash_table_destroy(t);
            if (memcmp(back, &n->state, sizeof(*back))) {
                told = true;
                fprintf(stderr, "vk-prepare: ShaderState has a member "
                                "shader_fields lacks\n");
            }
        }
        g_string_printf(line, "S %016" PRIx64 "%s", id, fields->str);
        append_line(out, line);
    }

    g_string_printf(line, "P %016" PRIx64, id);
    write_fields(line, pipe_fields, ARRAY_SIZE(pipe_fields), &n->pipe);
    if (add_known(text_hash(line->str, line->len))) {
        append_line(out, line);
    }
    if (!out->len) {
        return;
    }

    FILE *f = fopen(P.path, "ab");
    if (!f) {
        return;
    }
    if (ftell(f) == 0) {
        fputs(RECIPE_HEADER, f);
    } else if (P.newline_first) {
        fputc('\n', f);
    }
    P.newline_first = false;
    fwrite(out->str, 1, out->len, f);
    fclose(f);
}

/* A draw needs a pipeline this session has not made yet (pfifo thread). */
void pgraph_vk_prepare_note(PGRAPHVkState *r, const PipelineKey *key,
                            const ShaderState *state, int num_bindings,
                            int num_attributes)
{
    if (!P.writer) {
        return;
    }

    Note *n = g_new0(Note, 1);
    memcpy(&n->state, state, sizeof(*state));
    n->state.vsh.surface_scale_factor = 0;
    n->state.geom.tri_rot0 = n->state.geom.tri_rot1 = 0;

    PipeRecipe *p = &n->pipe;
    p->color_format = key->render_pass_state.color_format;
    if (key->render_pass_state.zeta_format != VK_FORMAT_UNDEFINED) {
        for (int i = 1; i < ARRAY_SIZE(r->kelvin_surface_zeta_vk_map); i++) {
            if (r->kelvin_surface_zeta_vk_map[i].vk_format ==
                key->render_pass_state.zeta_format) {
                p->zeta = i;
            }
        }
    }
    /* Only the bits build_pipeline_info() reads: the rest (alpha reference,
     * fog...) would make many recipes of one pipeline. */
    p->blend = key->regs[0] &
               (NV_PGRAPH_BLEND_EN | NV_PGRAPH_BLEND_SFACTOR |
                NV_PGRAPH_BLEND_DFACTOR | NV_PGRAPH_BLEND_EQN |
                NV_PGRAPH_BLEND_LOGICOP_ENABLE | NV_PGRAPH_BLEND_LOGICOP);
    p->control_0 =
        key->regs[2] &
        (NV_PGRAPH_CONTROL_0_ZENABLE | NV_PGRAPH_CONTROL_0_ZWRITEENABLE |
         NV_PGRAPH_CONTROL_0_ZFUNC | NV_PGRAPH_CONTROL_0_RED_WRITE_ENABLE |
         NV_PGRAPH_CONTROL_0_GREEN_WRITE_ENABLE |
         NV_PGRAPH_CONTROL_0_BLUE_WRITE_ENABLE |
         NV_PGRAPH_CONTROL_0_ALPHA_WRITE_ENABLE);
    if (key->regs[3] & NV_PGRAPH_CONTROL_1_STENCIL_TEST_ENABLE) {
        p->control_1 = key->regs[3] &
                       (NV_PGRAPH_CONTROL_1_STENCIL_TEST_ENABLE |
                        NV_PGRAPH_CONTROL_1_STENCIL_FUNC |
                        NV_PGRAPH_CONTROL_1_STENCIL_REF |
                        NV_PGRAPH_CONTROL_1_STENCIL_MASK_READ |
                        NV_PGRAPH_CONTROL_1_STENCIL_MASK_WRITE);
        p->control_2 = key->regs[4] & (NV_PGRAPH_CONTROL_2_STENCIL_OP_FAIL |
                                       NV_PGRAPH_CONTROL_2_STENCIL_OP_ZFAIL |
                                       NV_PGRAPH_CONTROL_2_STENCIL_OP_ZPASS);
    }
    p->setupraster = key->regs[6] & (NV_PGRAPH_SETUPRASTER_FRONTFACE |
                                     NV_PGRAPH_SETUPRASTER_CULLENABLE |
                                     NV_PGRAPH_SETUPRASTER_CULLCTRL);
    p->num_bindings = num_bindings;
    p->num_attributes = num_attributes;
    memcpy(p->bindings, key->binding_descriptions, num_bindings * 12);
    memcpy(p->attributes, key->attribute_descriptions, num_attributes * 16);

    g_thread_pool_push(P.writer, n, NULL);
}

static void recipe_to_key(PGRAPHVkState *r, const PipeRecipe *p,
                          PipelineKey *key)
{
    memset(key, 0, sizeof(*key));
    key->render_pass_state.color_format = p->color_format;
    if (p->zeta) {
        key->render_pass_state.zeta_format =
            r->kelvin_surface_zeta_vk_map[p->zeta].vk_format;
    }
    key->regs[0] = p->blend;
    key->regs[2] = p->control_0;
    key->regs[3] = p->control_1;
    key->regs[4] = p->control_2;
    key->regs[6] = p->setupraster;
    memcpy(key->binding_descriptions, p->bindings, sizeof(p->bindings));
    memcpy(key->attribute_descriptions, p->attributes, sizeof(p->attributes));
}

/* ---- Loading ------------------------------------------------------------ */

static bool recipe_sane(PGRAPHVkState *r, const PipeRecipe *p)
{
    bool color_ok = p->color_format == VK_FORMAT_UNDEFINED;
    for (int i = 0; i < ARRAY_SIZE(kelvin_surface_color_format_vk_map); i++) {
        color_ok |=
            p->color_format == kelvin_surface_color_format_vk_map[i].vk_format;
    }
    return color_ok && (p->color_format || p->zeta) &&
           p->zeta < ARRAY_SIZE(r->kelvin_surface_zeta_vk_map) &&
           p->num_bindings <= NV2A_VERTEXSHADER_ATTRIBUTES &&
           p->num_attributes <= NV2A_VERTEXSHADER_ATTRIBUTES;
}

static void load_recipes(PGRAPHVkState *r)
{
    g_autofree char *buf = NULL;
    gsize len = 0;
    if (!g_file_get_contents(P.path, &buf, &len, NULL) || !len) {
        return;
    }
    P.newline_first = buf[len - 1] != '\n';

    GHashTable *st = field_table(shader_fields, ARRAY_SIZE(shader_fields));
    GHashTable *pt = field_table(pipe_fields, ARRAY_SIZE(pipe_fields));
    int bad = 0;

    char *save = NULL;
    for (char *l = strtok_r(buf, "\n", &save); l;
         l = strtok_r(NULL, "\n", &save)) {
        char *star = strrchr(l, '*');
        if ((l[0] != 'S' && l[0] != 'P') || l[1] != ' ') {
            continue;               /* the header, or a kind from the future */
        }
        if (!star || star < l + 19 || star[-1] != ' ' ||
            strtoul(star + 1, NULL, 16) != line_check(l, star - 1 - l)) {
            bad++;
            continue;
        }
        star[-1] = '\0';
        size_t n = star - 1 - l;
        uint64_t id = g_ascii_strtoull(l + 2, NULL, 16);
        if (l[0] == 'S') {
            add_known(text_hash(l + 18, n - 18));
            ShaderState *s = g_new0(ShaderState, 1);
            read_fields(l + 18, st, s);
            s->vsh.surface_scale_factor = P.scale;
            pgraph_glsl_set_geom_winding(&s->geom,
                                         pgraph_vk_get_gpu_properties());
            g_hash_table_insert(P.shaders, g_memdup2(&id, sizeof(id)), s);
        } else {
            add_known(text_hash(l, n));
            Recipe rec = { .shader = id };
            read_fields(l + 18, pt, &rec.pipe);
            if (g_hash_table_contains(P.shaders, &id) &&
                recipe_sane(r, &rec.pipe)) {
                g_array_append_val(P.recipes, rec);
            } else {
                bad++;
            }
        }
    }
    g_hash_table_destroy(st);
    g_hash_table_destroy(pt);
    if (bad) {
        fprintf(stderr, "vk-prepare: %d unusable recipes ignored\n", bad);
    }
}

/* ---- Preparing ---------------------------------------------------------- */

static guint module_key_hash(gconstpointer k)
{
    return fast_hash(k, sizeof(ShaderModuleCacheKey));
}

static gboolean module_key_equal(gconstpointer a, gconstpointer b)
{
    return !memcmp(a, b, sizeof(ShaderModuleCacheKey));
}

static char *stamp_path(void)
{
    return g_strdup_printf("%s/shaders_vk/prepared_%s",
                           xemu_settings_get_base_path(), cfg_game);
}

static char *guard_path(void)
{
    return g_strdup_printf("%s.running", P.path);
}

/* "<number> <fingerprint>": the number if the file is there and matches. */
static int read_stamp(const char *path)
{
    g_autofree char *s = NULL;
    if (!g_file_get_contents(path, &s, NULL, NULL)) {
        return 0;
    }
    char *end;
    int n = strtol(s, &end, 10);
    return *end == ' ' && !strcmp(end + 1, P.fingerprint) ? n : 0;
}

static void write_stamp(const char *path, int n)
{
    g_autofree char *s = g_strdup_printf("%d %s", n, P.fingerprint);
    g_file_set_contents(path, s, -1, NULL);
}

static void prepare_worker(gpointer data, gpointer user_data)
{
    int i = GPOINTER_TO_INT(data) - 1;
    PGRAPHVkState *r = P.r;

    if (qatomic_read(&P.cancel)) {
        /* fall through to the count */
    } else if (P.phase == 0) {
        ShaderModuleCacheKey *k = g_ptr_array_index(P.module_keys, i);
        MString *code = pgraph_vk_gen_module_glsl(k);
        bool compiled;
        P.modules[i] = pgraph_vk_prepare_module(r, k->kind,
                                                mstring_get_str(code),
                                                &compiled);
        mstring_unref(code);
        if (compiled) {
            qatomic_inc(&P.compiled_modules);
        }
    } else {
        Recipe *rec = &g_array_index(P.recipes, Recipe, i);
        const ShaderState *s = g_hash_table_lookup(P.shaders, &rec->shader);
        g_autofree PipelineKey *key = g_new(PipelineKey, 1);
        VkShaderModule modules[3];
        for (int m = 0; m < 3; m++) {
            int idx = P.recipe_modules[i][m];
            modules[m] = idx >= 0 ? P.modules[idx] : VK_NULL_HANDLE;
        }
        recipe_to_key(r, &rec->pipe, key);
        int64_t t0 = g_get_monotonic_time();
        pgraph_vk_prepare_pipeline(r, key, s, modules, rec->pipe.num_bindings,
                                   rec->pipe.num_attributes,
                                   P.recipe_passes[i]);
        if (g_get_monotonic_time() - t0 >= COMPILED_US) {
            qatomic_inc(&P.compiled_pipelines);
        }
    }

    qatomic_inc(&g_vk_prepare_done);
    qemu_mutex_lock(&P.lock);
    if (--P.left == 0) {
        qemu_cond_signal(&P.cond);
    }
    qemu_mutex_unlock(&P.lock);
}

static void run_phase(int phase, int first, int count)
{
    if (first >= count) {
        return;
    }
    P.phase = phase;
    P.left = count - first;
    for (int i = first; i < count; i++) {
        g_thread_pool_push(P.pool, GINT_TO_POINTER(i + 1), NULL);
    }
    qemu_mutex_lock(&P.lock);
    bool slowed = false;
    while (P.left) {
        qemu_cond_timedwait(&P.cond, &P.lock, 50);
        if (!slowed && qatomic_read(&P.skip)) {
            /* The game is running: leave it its cores. */
            slowed = true;
            g_thread_pool_set_max_threads(P.pool, 2, NULL);
        }
    }
    qemu_mutex_unlock(&P.lock);
}

static void *prepare_thread(void *opaque)
{
    PGRAPHVkState *r = P.r;
    int64_t t0 = g_get_monotonic_time();
    g_autofree char *stamp = stamp_path();
    g_autofree char *guard = guard_path();
    int count = P.recipes->len;
    int first = MIN(read_stamp(stamp), count);

#if defined(__ANDROID__) || defined(ANDROID)
    /* Created from the pfifo thread, which is pinned to the big cores. */
    unsigned long all = ~0ul;
    syscall(__NR_sched_setaffinity, 0, sizeof(all), &all);
#endif

    /* A recipe that kills the emulator must not do so at every launch. */
    int crashes = read_stamp(guard);
    if (crashes >= MAX_CRASHES) {
        fprintf(stderr, "vk-prepare: did not finish %d times, not trying "
                        "again with this version\n", crashes);
        qatomic_set(&g_pgraph_prepare_hold, 0);
        return NULL;
    }
    write_stamp(guard, crashes + 1);

    /* The modules the recipes need, each once. */
    P.module_keys = g_ptr_array_new_with_free_func(g_free);
    P.recipe_modules = g_malloc_n(count, sizeof(*P.recipe_modules));
    P.recipe_passes = g_new0(VkRenderPass, count);
    GHashTable *index = g_hash_table_new(module_key_hash, module_key_equal);
    GArray *passes = g_array_new(false, false, sizeof(RenderPass));
    for (int i = first; i < count; i++) {
        Recipe *rec = &g_array_index(P.recipes, Recipe, i);
        ShaderModuleCacheKey keys[3];
        pgraph_vk_shader_module_keys(
            r, g_hash_table_lookup(P.shaders, &rec->shader), keys);
        for (int m = 0; m < 3; m++) {
            gpointer at;
            if (!keys[m].kind) {
                P.recipe_modules[i][m] = -1;
                continue;
            }
            if (!g_hash_table_lookup_extended(index, &keys[m], NULL, &at)) {
                ShaderModuleCacheKey *k = g_memdup2(&keys[m], sizeof(*k));
                at = GINT_TO_POINTER(P.module_keys->len);
                g_ptr_array_add(P.module_keys, k);
                g_hash_table_insert(index, k, at);
            }
            P.recipe_modules[i][m] = GPOINTER_TO_INT(at);
        }

        PipelineKey key;
        recipe_to_key(r, &rec->pipe, &key);
        for (int j = 0; j < passes->len; j++) {
            RenderPass *p = &g_array_index(passes, RenderPass, j);
            if (!memcmp(&p->state, &key.render_pass_state, sizeof(p->state))) {
                P.recipe_passes[i] = p->render_pass;
            }
        }
        if (P.recipe_passes[i] == VK_NULL_HANDLE) {
            RenderPass p = { .state = key.render_pass_state };
            p.render_pass = pgraph_vk_create_render_pass(r, &p.state);
            g_array_append_val(passes, p);
            P.recipe_passes[i] = p.render_pass;
        }
    }
    g_hash_table_destroy(index);
    P.modules = g_new0(VkShaderModule, P.module_keys->len);

    qatomic_set(&g_vk_prepare_total, P.module_keys->len + count - first);

    /* Nothing else is running yet, but leave a core for the screen. */
    int threads = MAX(2, (int)g_get_num_processors() - 1);
    P.pool = g_thread_pool_new(prepare_worker, NULL, threads, TRUE, NULL);
    run_phase(0, 0, P.module_keys->len);
    int64_t t1 = g_get_monotonic_time();
    run_phase(1, first, count);
    int64_t t2 = g_get_monotonic_time();
    g_thread_pool_free(P.pool, FALSE, TRUE);

    /* Saved before the stamp, which says that it was. */
    if (!qatomic_read(&P.cancel)) {
        if (P.compiled_pipelines) {
            pgraph_vk_save_pipeline_cache_now(r);
            qatomic_set(&P.saved, true);
        }
        write_stamp(stamp, count);
    }
    unlink(guard);
    bool skipped = qatomic_read(&P.skip);
    qatomic_set(&g_pgraph_prepare_hold, 0);

    fprintf(stderr,
            "vk-prepare: %d of %d recipes checked%s: %u shaders (%d compiled) "
            "%d ms, %d pipelines (%d compiled) %d ms, %d ms in all\n",
            count - first, count, skipped ? ", skipped to the background" : "",
            P.module_keys->len, P.compiled_modules, (int)((t1 - t0) / 1000),
            count - first, P.compiled_pipelines, (int)((t2 - t1) / 1000),
            (int)((g_get_monotonic_time() - t0) / 1000));

    for (int i = 0; i < P.module_keys->len; i++) {
        vkDestroyShaderModule(r->device, P.modules[i], NULL);
    }
    for (int j = 0; j < passes->len; j++) {
        vkDestroyRenderPass(r->device,
                            g_array_index(passes, RenderPass, j).render_pass,
                            NULL);
    }
    g_array_free(passes, true);
    g_ptr_array_free(P.module_keys, true);
    g_free(P.modules);
    g_free(P.recipe_modules);
    g_free(P.recipe_passes);
    return NULL;
}

/* The pipeline cache started empty (cleared, or another driver's): whatever
 * was prepared into the old one is gone, for every game. */
static void forget_stamps(void)
{
    g_autofree char *dir = g_strdup_printf("%s/shaders_vk",
                                           xemu_settings_get_base_path());
    GDir *d = g_dir_open(dir, 0, NULL);
    const char *name;
    while (d && (name = g_dir_read_name(d))) {
        if (g_str_has_prefix(name, "prepared_")) {
            g_autofree char *p = g_build_filename(dir, name, NULL);
            unlink(p);
        }
    }
    if (d) {
        g_dir_close(d);
    }
}

/* End of renderer init, on the pfifo thread.  Releases the console at once
 * when there is nothing to prepare. */
void pgraph_vk_prepare_start(PGRAPHState *pg)
{
    PGRAPHVkState *r = pg->vk_renderer_state;

    if (!cfg_game || !cfg_game[0] || P.writer ||
        !pgraph_vk_spv_disk_cache_enabled()) {
        qatomic_set(&g_pgraph_prepare_hold, 0);
        return;
    }
    if (r->pipeline_cache_started_empty) {
        forget_stamps();
    }

    int64_t t0 = g_get_monotonic_time();
    g_autofree char *dir = g_strdup_printf("%s/shader_recipes",
                                           xemu_settings_get_base_path());
    g_autofree char *spv = g_strdup_printf("%s/shaders_vk",
                                           xemu_settings_get_base_path());
    g_mkdir_with_parents(dir, 0755);
    g_mkdir_with_parents(spv, 0755);

    P.r = r;
    P.path = g_strdup_printf("%s/%s.txt", dir, cfg_game);
    /* Start at the game's scale.  The app otherwise applies it on the first
     * frame, and the shaders before that were compiled for another one. */
    g_config.display.quality.surface_scale = cfg_scale;
    pgraph_vk_reload_surface_scale_factor(pg);
    P.scale = pg->surface_scale_factor;
    P.known = g_hash_table_new_full(g_int64_hash, g_int64_equal, g_free, NULL);
    P.shaders =
        g_hash_table_new_full(g_int64_hash, g_int64_equal, g_free, g_free);
    P.recipes = g_array_new(false, false, sizeof(Recipe));
    load_recipes(r);

    /* Whatever decides what the caches hold for a recipe. */
    GString *fp = g_string_new(NULL);
    g_string_append_printf(fp, "%s api%x drv%x scale%u ", cfg_build,
                           r->vk_api_version, r->device_props.driverVersion,
                           P.scale);
    for (int i = 0; i < VK_UUID_SIZE; i++) {
        g_string_append_printf(fp, "%02x",
                               r->device_props.pipelineCacheUUID[i]);
    }
    P.fingerprint = g_string_free(fp, false);

    P.writer = g_thread_pool_new(writer_func, NULL, 1, FALSE, NULL);

    g_autofree char *stamp = stamp_path();
    int done = read_stamp(stamp), count = P.recipes->len;
    fprintf(stderr, "vk-prepare: %d recipes, %d already prepared (read in "
                    "%d ms)\n", count, MIN(done, count),
            (int)((g_get_monotonic_time() - t0) / 1000));
    if (done >= count) {
        qatomic_set(&g_pgraph_prepare_hold, 0);
        return;
    }
    qemu_mutex_init(&P.lock);
    qemu_cond_init(&P.cond);
    P.thread_started = true;
    qemu_thread_create(&P.thread, "vk.prepare", prepare_thread, NULL,
                       QEMU_THREAD_JOINABLE);
}

/* Before the device goes away. */
void pgraph_vk_prepare_finalize(PGRAPHVkState *r)
{
    if (P.thread_started) {
        qatomic_set(&P.cancel, 1);
        qemu_thread_join(&P.thread);
        P.thread_started = false;
    }
}
