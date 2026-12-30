#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0601
#endif
#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#define WIN32_LEAN_AND_MEAN

#include <windows.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include "com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge.h"

#define SPORE_OVERLAY_CLASS_NAME L"SporePermanentDeathOverlayWindow"
#define SPORE_OVERLAY_TIMER_ID   1u
#define SPORE_OVERLAY_POLL_MS    16u
#define SPORE_TEXT_MAX_LEN       256
#define SPORE_MAX_BTN_PIXELS     (512 * 128)
#define SPORE_METRICS_COUNT      10

/* Vanilla 1.20.1 DeathScreen ARGB gradient colors:
 * top    = 1615855616  = 0x60500000
 * bottom = -1602211792 = 0xA0803030
 */
#define VANILLA_BG_TOP_A 0x60u
#define VANILLA_BG_TOP_R 0x50u
#define VANILLA_BG_TOP_G 0x00u
#define VANILLA_BG_TOP_B 0x00u

#define VANILLA_BG_BOT_A 0xA0u
#define VANILLA_BG_BOT_R 0x80u
#define VANILLA_BG_BOT_G 0x30u
#define VANILLA_BG_BOT_B 0x30u

#define VANILLA_COLOR_WHITE        0xFFFFFFu
#define VANILLA_COLOR_YELLOW       0xFFFF55u
#define VANILLA_COLOR_BTN_DISABLED 0xA0A0A0u

typedef struct {
    HWND target_hwnd;
    int target_was_glfw;
    int initial_gui_scale;
    int configured_scale;
    int force_unicode;
    wchar_t title[SPORE_TEXT_MAX_LEN];
    wchar_t cause[SPORE_TEXT_MAX_LEN];
    wchar_t score_prefix[SPORE_TEXT_MAX_LEN];
    wchar_t score_value[SPORE_TEXT_MAX_LEN];
    wchar_t btn_respawn[SPORE_TEXT_MAX_LEN];
    wchar_t btn_title[SPORE_TEXT_MAX_LEN];
    uint32_t *btn_tex_argb;
    int btn_tex_w;
    int btn_tex_h;
} SporeOverlayConfig;

typedef struct {
    SporeOverlayConfig cfg;
    HWND overlay_hwnd;
    HDC mem_dc;
    HBITMAP dib_bitmap;
    HGDIOBJ old_bitmap;
    uint32_t *dib_pixels;
    int cur_x;
    int cur_y;
    int cur_w;
    int cur_h;
    int last_valid_x;
    int last_valid_y;
    int last_valid_w;
    int last_valid_h;
    int has_last_valid_rect;
    int has_rendered;
    int is_visible;
    int closing;
    int fallback_direct_dc;
    ULONGLONG missing_target_since;
    ULONGLONG last_topmost_assert_tick;
} SporeOverlayRuntime;

static volatile LONG g_armed = 0;
static volatile LONG g_overlay_created = 0;
static volatile LONG g_overlay_visible = 0;
static volatile LONG g_overlay_width = 0;
static volatile LONG g_overlay_height = 0;
static volatile LONG g_render_count = 0;
static volatile LONG g_fallback_direct_dc = 0;
static volatile LONG g_sample_top_argb = 0;
static volatile LONG g_sample_bottom_argb = 0;
static volatile LONG g_sample_button_argb = 0;
static volatile LONG64 g_overlay_hwnd_val = 0;

/* --------------------------------------------------------------------------
 * Compact proportional 5x7 Minecraft-like pixel font for pure-ASCII screens.
 * Each entry has width (1..5) and 7 rows where bit 4 is leftmost pixel.
 * -------------------------------------------------------------------------- */
typedef struct {
    uint8_t width;
    uint8_t rows[7];
} PixelGlyph;

static const PixelGlyph *get_ascii_glyph(wchar_t ch) {
    static const PixelGlyph table[95] = {
        /* 32 ' ' */ { 3, {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00} },
        /* 33 '!' */ { 1, {0x10, 0x10, 0x10, 0x10, 0x10, 0x00, 0x10} },
        /* 34 '"' */ { 3, {0x14, 0x14, 0x00, 0x00, 0x00, 0x00, 0x00} },
        /* 35 '#' */ { 5, {0x0A, 0x1F, 0x0A, 0x0A, 0x1F, 0x0A, 0x00} },
        /* 36 '$' */ { 5, {0x04, 0x0F, 0x14, 0x0E, 0x05, 0x1E, 0x04} },
        /* 37 '%' */ { 5, {0x18, 0x19, 0x02, 0x04, 0x08, 0x13, 0x03} },
        /* 38 '&' */ { 5, {0x0C, 0x12, 0x14, 0x08, 0x15, 0x12, 0x0D} },
        /* 39 '\''*/ { 1, {0x10, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00} },
        /* 40 '(' */ { 3, {0x04, 0x08, 0x10, 0x10, 0x10, 0x08, 0x04} },
        /* 41 ')' */ { 3, {0x10, 0x08, 0x04, 0x04, 0x04, 0x08, 0x10} },
        /* 42 '*' */ { 3, {0x00, 0x14, 0x08, 0x14, 0x00, 0x00, 0x00} },
        /* 43 '+' */ { 5, {0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00} },
        /* 44 ',' */ { 2, {0x00, 0x00, 0x00, 0x00, 0x00, 0x08, 0x10} },
        /* 45 '-' */ { 5, {0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00} },
        /* 46 '.' */ { 1, {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10} },
        /* 47 '/' */ { 5, {0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10} },
        /* 48 '0' */ { 5, {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E} },
        /* 49 '1' */ { 5, {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E} },
        /* 50 '2' */ { 5, {0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F} },
        /* 51 '3' */ { 5, {0x0E, 0x11, 0x01, 0x06, 0x01, 0x11, 0x0E} },
        /* 52 '4' */ { 5, {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02} },
        /* 53 '5' */ { 5, {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E} },
        /* 54 '6' */ { 5, {0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E} },
        /* 55 '7' */ { 5, {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08} },
        /* 56 '8' */ { 5, {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E} },
        /* 57 '9' */ { 5, {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C} },
        /* 58 ':' */ { 1, {0x00, 0x10, 0x00, 0x00, 0x00, 0x10, 0x00} },
        /* 59 ';' */ { 2, {0x00, 0x08, 0x00, 0x00, 0x00, 0x08, 0x10} },
        /* 60 '<' */ { 4, {0x02, 0x04, 0x08, 0x10, 0x08, 0x04, 0x02} },
        /* 61 '=' */ { 5, {0x00, 0x00, 0x1F, 0x00, 0x1F, 0x00, 0x00} },
        /* 62 '>' */ { 4, {0x10, 0x08, 0x04, 0x02, 0x04, 0x08, 0x10} },
        /* 63 '?' */ { 5, {0x0E, 0x11, 0x01, 0x06, 0x04, 0x00, 0x04} },
        /* 64 '@' */ { 5, {0x0E, 0x11, 0x17, 0x15, 0x17, 0x10, 0x0E} },
        /* 65 'A' */ { 5, {0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11} },
        /* 66 'B' */ { 5, {0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E} },
        /* 67 'C' */ { 5, {0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E} },
        /* 68 'D' */ { 5, {0x1E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x1E} },
        /* 69 'E' */ { 5, {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F} },
        /* 70 'F' */ { 5, {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10} },
        /* 71 'G' */ { 5, {0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F} },
        /* 72 'H' */ { 5, {0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11} },
        /* 73 'I' */ { 3, {0x1C, 0x08, 0x08, 0x08, 0x08, 0x08, 0x1C} },
        /* 74 'J' */ { 5, {0x01, 0x01, 0x01, 0x01, 0x11, 0x11, 0x0E} },
        /* 75 'K' */ { 5, {0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11} },
        /* 76 'L' */ { 5, {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F} },
        /* 77 'M' */ { 5, {0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11} },
        /* 78 'N' */ { 5, {0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11} },
        /* 79 'O' */ { 5, {0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E} },
        /* 80 'P' */ { 5, {0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10} },
        /* 81 'Q' */ { 5, {0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D} },
        /* 82 'R' */ { 5, {0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11} },
        /* 83 'S' */ { 5, {0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E} },
        /* 84 'T' */ { 5, {0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04} },
        /* 85 'U' */ { 5, {0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E} },
        /* 86 'V' */ { 5, {0x11, 0x11, 0x11, 0x11, 0x0A, 0x0A, 0x04} },
        /* 87 'W' */ { 5, {0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11} },
        /* 88 'X' */ { 5, {0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11} },
        /* 89 'Y' */ { 5, {0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04} },
        /* 90 'Z' */ { 5, {0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F} },
        /* 91 '[' */ { 3, {0x1C, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1C} },
        /* 92 '\\'*/ { 5, {0x10, 0x08, 0x08, 0x04, 0x02, 0x02, 0x01} },
        /* 93 ']' */ { 3, {0x1C, 0x04, 0x04, 0x04, 0x04, 0x04, 0x1C} },
        /* 94 '^' */ { 5, {0x04, 0x0A, 0x11, 0x00, 0x00, 0x00, 0x00} },
        /* 95 '_' */ { 5, {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F} },
        /* 96 '`' */ { 2, {0x10, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00} },
        /* 97 'a' */ { 5, {0x00, 0x00, 0x0E, 0x01, 0x0F, 0x11, 0x0F} },
        /* 98 'b' */ { 5, {0x10, 0x10, 0x1E, 0x11, 0x11, 0x11, 0x1E} },
        /* 99 'c' */ { 5, {0x00, 0x00, 0x0E, 0x10, 0x10, 0x10, 0x0E} },
        /* 100 'd'*/ { 5, {0x01, 0x01, 0x0F, 0x11, 0x11, 0x11, 0x0F} },
        /* 101 'e'*/ { 5, {0x00, 0x00, 0x0E, 0x11, 0x1F, 0x10, 0x0E} },
        /* 102 'f'*/ { 4, {0x06, 0x08, 0x1C, 0x08, 0x08, 0x08, 0x08} },
        /* 103 'g'*/ { 5, {0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x0E} },
        /* 104 'h'*/ { 5, {0x10, 0x10, 0x1E, 0x11, 0x11, 0x11, 0x11} },
        /* 105 'i'*/ { 1, {0x10, 0x00, 0x10, 0x10, 0x10, 0x10, 0x10} },
        /* 106 'j'*/ { 4, {0x04, 0x00, 0x04, 0x04, 0x04, 0x14, 0x08} },
        /* 107 'k'*/ { 4, {0x10, 0x10, 0x12, 0x14, 0x18, 0x14, 0x12} },
        /* 108 'l'*/ { 2, {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x08} },
        /* 109 'm'*/ { 5, {0x00, 0x00, 0x1A, 0x15, 0x15, 0x15, 0x15} },
        /* 110 'n'*/ { 5, {0x00, 0x00, 0x1E, 0x11, 0x11, 0x11, 0x11} },
        /* 111 'o'*/ { 5, {0x00, 0x00, 0x0E, 0x11, 0x11, 0x11, 0x0E} },
        /* 112 'p'*/ { 5, {0x00, 0x00, 0x1E, 0x11, 0x1E, 0x10, 0x10} },
        /* 113 'q'*/ { 5, {0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x01} },
        /* 114 'r'*/ { 5, {0x00, 0x00, 0x16, 0x19, 0x10, 0x10, 0x10} },
        /* 115 's'*/ { 5, {0x00, 0x00, 0x0F, 0x10, 0x0E, 0x01, 0x1E} },
        /* 116 't'*/ { 4, {0x08, 0x08, 0x1C, 0x08, 0x08, 0x08, 0x06} },
        /* 117 'u'*/ { 5, {0x00, 0x00, 0x11, 0x11, 0x11, 0x11, 0x0F} },
        /* 118 'v'*/ { 5, {0x00, 0x00, 0x11, 0x11, 0x11, 0x0A, 0x04} },
        /* 119 'w'*/ { 5, {0x00, 0x00, 0x11, 0x11, 0x15, 0x15, 0x0A} },
        /* 120 'x'*/ { 5, {0x00, 0x00, 0x11, 0x0A, 0x04, 0x0A, 0x11} },
        /* 121 'y'*/ { 5, {0x00, 0x00, 0x11, 0x11, 0x0F, 0x01, 0x0E} },
        /* 122 'z'*/ { 5, {0x00, 0x00, 0x1F, 0x02, 0x04, 0x08, 0x1F} },
        /* 123 '{'*/ { 3, {0x04, 0x08, 0x08, 0x10, 0x08, 0x08, 0x04} },
        /* 124 '|'*/ { 1, {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10} },
        /* 125 '}'*/ { 3, {0x10, 0x08, 0x08, 0x04, 0x08, 0x08, 0x10} },
        /* 126 '~'*/ { 5, {0x08, 0x15, 0x02, 0x00, 0x00, 0x00, 0x00} }
    };
    if (ch >= 32 && ch <= 126) {
        return &table[ch - 32];
    }
    return &table['?' - 32];
}

static int string_is_pure_ascii(const wchar_t *s) {
    if (!s) {
        return 1;
    }
    while (*s) {
        if (*s < 32 || *s > 126) {
            return 0;
        }
        ++s;
    }
    return 1;
}

static uint32_t premultiply_argb(uint32_t a, uint32_t r, uint32_t g, uint32_t b) {
    uint32_t pr = (r * a + 127u) / 255u;
    uint32_t pg = (g * a + 127u) / 255u;
    uint32_t pb = (b * a + 127u) / 255u;
    return (a << 24) | (pr << 16) | (pg << 8) | pb;
}

static void blend_pixel_over_premul(uint32_t *dst_pixel, uint32_t src_a, uint32_t src_r, uint32_t src_g, uint32_t src_b) {
    if (src_a == 0u) {
        return;
    }
    if (src_a >= 255u) {
        *dst_pixel = (0xFFu << 24) | (src_r << 16) | (src_g << 8) | src_b;
        return;
    }
    uint32_t dst = *dst_pixel;
    uint32_t dst_a = (dst >> 24) & 0xFFu;
    uint32_t dst_r = (dst >> 16) & 0xFFu;
    uint32_t dst_g = (dst >> 8) & 0xFFu;
    uint32_t dst_b = dst & 0xFFu;

    uint32_t sp_r = (src_r * src_a + 127u) / 255u;
    uint32_t sp_g = (src_g * src_a + 127u) / 255u;
    uint32_t sp_b = (src_b * src_a + 127u) / 255u;

    uint32_t inv_a = 255u - src_a;
    uint32_t out_a = src_a + (dst_a * inv_a + 127u) / 255u;
    uint32_t out_r = sp_r + (dst_r * inv_a + 127u) / 255u;
    uint32_t out_g = sp_g + (dst_g * inv_a + 127u) / 255u;
    uint32_t out_b = sp_b + (dst_b * inv_a + 127u) / 255u;
    if (out_a > 255u) out_a = 255u;
    if (out_r > out_a) out_r = out_a;
    if (out_g > out_a) out_g = out_a;
    if (out_b > out_a) out_b = out_a;
    *dst_pixel = (out_a << 24) | (out_r << 16) | (out_g << 8) | out_b;
}

static uint32_t vanilla_shadow_rgb(uint32_t rgb) {
    return (rgb & 0xFCFCFCu) >> 2;
}

static int calculate_vanilla_gui_scale(int fb_w, int fb_h, int configured_scale, int force_unicode) {
    int i = 1;
    if (fb_w <= 0 || fb_h <= 0) {
        return 1;
    }
    while (i != configured_scale && i < fb_w && i < fb_h
           && (fb_w / (i + 1)) >= 320 && (fb_h / (i + 1)) >= 240) {
        ++i;
    }
    if (force_unicode && (i % 2) != 0) {
        ++i;
    }
    if (i < 1) {
        i = 1;
    }
    return i;
}

static void draw_vanilla_background(uint32_t *pixels, int w, int h) {
    int y, x;
    if (!pixels || w <= 0 || h <= 0) {
        return;
    }
    for (y = 0; y < h; ++y) {
        double t = (h > 1) ? ((double)y / (double)(h - 1)) : 0.0;
        uint32_t a = (uint32_t)(VANILLA_BG_TOP_A + (VANILLA_BG_BOT_A - VANILLA_BG_TOP_A) * t + 0.5);
        uint32_t r = (uint32_t)(VANILLA_BG_TOP_R + (VANILLA_BG_BOT_R - VANILLA_BG_TOP_R) * t + 0.5);
        uint32_t g = (uint32_t)(VANILLA_BG_TOP_G + (VANILLA_BG_BOT_G - VANILLA_BG_TOP_G) * t + 0.5);
        uint32_t b = (uint32_t)(VANILLA_BG_TOP_B + (VANILLA_BG_BOT_B - VANILLA_BG_TOP_B) * t + 0.5);
        uint32_t row_val = premultiply_argb(a, r, g, b);
        uint32_t *row = pixels + (size_t)y * (size_t)w;
        for (x = 0; x < w; ++x) {
            row[x] = row_val;
        }
    }
}

static uint32_t procedural_stone_button_pixel(int u, int v, int bw, int bh) {
    /* Vanilla disabled button (widgets.png u=0..199, v=46..65):
     * 1px solid black outer frame, subtle dark stone inner bevel & grain.
     */
    if (u <= 0 || v <= 0 || u >= bw - 1 || v >= bh - 1) {
        return 0xFF000000u;
    }
    uint32_t hash = (uint32_t)(u * 374761393u + v * 668265263u);
    hash = (hash ^ (hash >> 13)) * 1274126177u;
    hash ^= (hash >> 16);
    int grain = (int)(hash % 9u) - 4;
    int base = 56;
    if (v == 1 || u == 1) {
        base = 64;
    } else if (v >= bh - 3) {
        base = 44;
    } else if (u == bw - 2) {
        base = 48;
    }
    int c = base + grain;
    if (c < 28) c = 28;
    if (c > 84) c = 84;
    return (0xFFu << 24) | ((uint32_t)c << 16) | ((uint32_t)c << 8) | (uint32_t)c;
}

static void draw_vanilla_button(
    uint32_t *pixels, int fb_w, int fb_h,
    int dst_x, int dst_y, int dst_w, int dst_h,
    const uint32_t *tex_argb, int tex_w, int tex_h
) {
    int py, px;
    if (!pixels || dst_w <= 0 || dst_h <= 0) {
        return;
    }
    int use_tex = (tex_argb != NULL && tex_w > 0 && tex_h > 0);
    for (py = 0; py < dst_h; ++py) {
        int y = dst_y + py;
        if (y < 0 || y >= fb_h) {
            continue;
        }
        int sy = use_tex ? ((py * tex_h) / dst_h) : ((py * 20) / dst_h);
        if (use_tex && sy >= tex_h) sy = tex_h - 1;
        if (!use_tex && sy >= 20) sy = 19;
        uint32_t *row = pixels + (size_t)y * (size_t)fb_w;
        for (px = 0; px < dst_w; ++px) {
            int x = dst_x + px;
            if (x < 0 || x >= fb_w) {
                continue;
            }
            int sx = use_tex ? ((px * tex_w) / dst_w) : ((px * 200) / dst_w);
            if (use_tex && sx >= tex_w) sx = tex_w - 1;
            if (!use_tex && sx >= 200) sx = 199;
            uint32_t argb = use_tex
                ? tex_argb[(size_t)sy * (size_t)tex_w + (size_t)sx]
                : procedural_stone_button_pixel(sx, sy, 200, 20);
            uint32_t a = (argb >> 24) & 0xFFu;
            uint32_t r = (argb >> 16) & 0xFFu;
            uint32_t g = (argb >> 8) & 0xFFu;
            uint32_t b = argb & 0xFFu;
            blend_pixel_over_premul(&row[x], a, r, g, b);
        }
    }
}

static int measure_pixel_text_w(const wchar_t *text, int pixel_scale) {
    int total = 0;
    if (!text || !*text || pixel_scale <= 0) {
        return 0;
    }
    while (*text) {
        const PixelGlyph *g = get_ascii_glyph(*text);
        total += (int)(g->width + 1) * pixel_scale;
        ++text;
    }
    return total > pixel_scale ? (total - pixel_scale) : total;
}

static void draw_pixel_text_pass(
    uint32_t *pixels, int fb_w, int fb_h,
    const wchar_t *text, int start_x, int start_y,
    int pixel_scale, uint32_t rgb
) {
    uint32_t r = (rgb >> 16) & 0xFFu;
    uint32_t g = (rgb >> 8) & 0xFFu;
    uint32_t b = rgb & 0xFFu;
    int cursor_x = start_x;
    if (!pixels || !text || pixel_scale <= 0) {
        return;
    }
    while (*text) {
        const PixelGlyph *gl = get_ascii_glyph(*text);
        int gy, gx, sy, sx;
        for (gy = 0; gy < 7; ++gy) {
            uint8_t bits = gl->rows[gy];
            for (gx = 0; gx < (int)gl->width; ++gx) {
                if ((bits & (1u << (4 - gx))) == 0u) {
                    continue;
                }
                for (sy = 0; sy < pixel_scale; ++sy) {
                    int py = start_y + gy * pixel_scale + sy;
                    if (py < 0 || py >= fb_h) continue;
                    uint32_t *row = pixels + (size_t)py * (size_t)fb_w;
                    for (sx = 0; sx < pixel_scale; ++sx) {
                        int px = cursor_x + gx * pixel_scale + sx;
                        if (px < 0 || px >= fb_w) continue;
                        blend_pixel_over_premul(&row[px], 255u, r, g, b);
                    }
                }
            }
        }
        cursor_x += (int)(gl->width + 1) * pixel_scale;
        ++text;
    }
}

static void draw_pixel_text_shadowed(
    uint32_t *pixels, int fb_w, int fb_h,
    const wchar_t *text, int x, int y,
    int pixel_scale, uint32_t rgb
) {
    uint32_t shadow = vanilla_shadow_rgb(rgb);
    draw_pixel_text_pass(pixels, fb_w, fb_h, text, x + pixel_scale, y + pixel_scale, pixel_scale, shadow);
    draw_pixel_text_pass(pixels, fb_w, fb_h, text, x, y, pixel_scale, rgb);
}

/* Pure GDI32 Mask-to-ARGB Unicode text renderer (solves GDI alpha-zeroing bug). */
static HFONT create_overlay_gdi_font(int pixel_height, int bold) {
    LOGFONTW lf;
    memset(&lf, 0, sizeof(lf));
    lf.lfHeight = -pixel_height;
    lf.lfWeight = bold ? FW_BOLD : FW_SEMIBOLD;
    lf.lfCharSet = DEFAULT_CHARSET;
    lf.lfOutPrecision = OUT_TT_PRECIS;
    lf.lfClipPrecision = CLIP_DEFAULT_PRECIS;
    lf.lfQuality = ANTIALIASED_QUALITY;
    lf.lfPitchAndFamily = DEFAULT_PITCH | FF_SWISS;
    wcsncpy(lf.lfFaceName, L"Microsoft YaHei UI", LF_FACESIZE - 1);
    HFONT font = CreateFontIndirectW(&lf);
    if (!font) {
        wcsncpy(lf.lfFaceName, L"Segoe UI", LF_FACESIZE - 1);
        font = CreateFontIndirectW(&lf);
    }
    return font;
}

static int measure_gdi_text_w(HDC ref_dc, HFONT font, const wchar_t *text, int *out_h) {
    SIZE sz;
    sz.cx = 0;
    sz.cy = 0;
    if (!ref_dc || !font || !text || !*text) {
        if (out_h) *out_h = 0;
        return 0;
    }
    HGDIOBJ old_font = SelectObject(ref_dc, font);
    GetTextExtentPoint32W(ref_dc, text, (int)wcslen(text), &sz);
    SelectObject(ref_dc, old_font);
    if (out_h) *out_h = sz.cy;
    return sz.cx;
}

static void draw_gdi_text_shadowed(
    HDC ref_dc, uint32_t *dst_pixels, int fb_w, int fb_h,
    HFONT font, const wchar_t *text,
    int dst_x, int dst_y, int shadow_offset, uint32_t rgb
) {
    int text_h = 0;
    int text_w = measure_gdi_text_w(ref_dc, font, text, &text_h);
    if (text_w <= 0 || text_h <= 0) {
        return;
    }
    int mask_w = text_w + 8 + shadow_offset * 2;
    int mask_h = text_h + 8;

    BITMAPINFO bmi;
    memset(&bmi, 0, sizeof(bmi));
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = mask_w;
    bmi.bmiHeader.biHeight = -mask_h;
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    uint32_t *mask_pixels = NULL;
    HDC mask_dc = CreateCompatibleDC(ref_dc);
    if (!mask_dc) {
        return;
    }
    HBITMAP mask_bmp = CreateDIBSection(mask_dc, &bmi, DIB_RGB_COLORS, (void **)&mask_pixels, NULL, 0);
    if (!mask_bmp || !mask_pixels) {
        if (mask_bmp) DeleteObject(mask_bmp);
        DeleteDC(mask_dc);
        return;
    }
    memset(mask_pixels, 0, (size_t)mask_w * (size_t)mask_h * sizeof(uint32_t));

    HGDIOBJ old_bmp = SelectObject(mask_dc, mask_bmp);
    HGDIOBJ old_font = SelectObject(mask_dc, font);
    SetBkMode(mask_dc, TRANSPARENT);
    SetTextColor(mask_dc, RGB(255, 255, 255));
    TextOutW(mask_dc, 2, 2, text, (int)wcslen(text));
    GdiFlush();

    uint32_t shadow_rgb = vanilla_shadow_rgb(rgb);
    uint32_t sr = (shadow_rgb >> 16) & 0xFFu;
    uint32_t sg = (shadow_rgb >> 8) & 0xFFu;
    uint32_t sb = shadow_rgb & 0xFFu;
    uint32_t fr = (rgb >> 16) & 0xFFu;
    uint32_t fg = (rgb >> 8) & 0xFFu;
    uint32_t fb = rgb & 0xFFu;

    int my, mx;
    /* Pass 1: Vanilla drop shadow */
    for (my = 0; my < mask_h; ++my) {
        int py = dst_y + my - 2 + shadow_offset;
        if (py < 0 || py >= fb_h) continue;
        const uint32_t *mrow = mask_pixels + (size_t)my * (size_t)mask_w;
        uint32_t *drow = dst_pixels + (size_t)py * (size_t)fb_w;
        for (mx = 0; mx < mask_w; ++mx) {
            uint32_t cov = (mrow[mx] >> 8) & 0xFFu; /* grayscale green channel */
            if (cov == 0u) continue;
            int px = dst_x + mx - 2 + shadow_offset;
            if (px < 0 || px >= fb_w) continue;
            blend_pixel_over_premul(&drow[px], cov, sr, sg, sb);
        }
    }
    /* Pass 2: Foreground glyph */
    for (my = 0; my < mask_h; ++my) {
        int py = dst_y + my - 2;
        if (py < 0 || py >= fb_h) continue;
        const uint32_t *mrow = mask_pixels + (size_t)my * (size_t)mask_w;
        uint32_t *drow = dst_pixels + (size_t)py * (size_t)fb_w;
        for (mx = 0; mx < mask_w; ++mx) {
            uint32_t cov = (mrow[mx] >> 8) & 0xFFu;
            if (cov == 0u) continue;
            int px = dst_x + mx - 2;
            if (px < 0 || px >= fb_w) continue;
            blend_pixel_over_premul(&drow[px], cov, fr, fg, fb);
        }
    }

    SelectObject(mask_dc, old_font);
    SelectObject(mask_dc, old_bmp);
    DeleteObject(mask_bmp);
    DeleteDC(mask_dc);
}

static void render_vanilla_death_screen(SporeOverlayRuntime *rt, int w, int h) {
    if (!rt || !rt->dib_pixels || w <= 0 || h <= 0) {
        return;
    }

    draw_vanilla_background(rt->dib_pixels, w, h);

    int scale = calculate_vanilla_gui_scale(w, h, rt->cfg.configured_scale, rt->cfg.force_unicode);
    if (rt->cfg.initial_gui_scale > 0 && rt->cfg.configured_scale > 0 && scale > rt->cfg.initial_gui_scale) {
        scale = rt->cfg.initial_gui_scale;
    }
    int gui_w = (w + scale - 1) / scale;
    int gui_h = (h + scale - 1) / scale;

    /* Vanilla DeathScreen button coordinates */
    int btn_gui_x = gui_w / 2 - 100;
    int btn1_gui_y = gui_h / 4 + 72;
    int btn2_gui_y = gui_h / 4 + 96;
    int btn_px_x = btn_gui_x * scale;
    int btn1_px_y = btn1_gui_y * scale;
    int btn2_px_y = btn2_gui_y * scale;
    int btn_px_w = 200 * scale;
    int btn_px_h = 20 * scale;

    draw_vanilla_button(rt->dib_pixels, w, h, btn_px_x, btn1_px_y, btn_px_w, btn_px_h,
                        rt->cfg.btn_tex_argb, rt->cfg.btn_tex_w, rt->cfg.btn_tex_h);
    draw_vanilla_button(rt->dib_pixels, w, h, btn_px_x, btn2_px_y, btn_px_w, btn_px_h,
                        rt->cfg.btn_tex_argb, rt->cfg.btn_tex_w, rt->cfg.btn_tex_h);

    /* Choose crisp Minecraft-style bitmap pixel font for pure-ASCII locales,
     * and antialiased GDI Unicode compositor for CJK / non-ASCII locales.
     */
    int use_pixel_font =
        string_is_pure_ascii(rt->cfg.title) &&
        string_is_pure_ascii(rt->cfg.cause) &&
        string_is_pure_ascii(rt->cfg.score_prefix) &&
        string_is_pure_ascii(rt->cfg.score_value) &&
        string_is_pure_ascii(rt->cfg.btn_respawn) &&
        string_is_pure_ascii(rt->cfg.btn_title);

    int center_x = (gui_w * scale) / 2;

    if (use_pixel_font) {
        /* Title: 2x scaled at gui_y = 60 (30 * 2) */
        int title_scale = scale * 2;
        int title_w = measure_pixel_text_w(rt->cfg.title, title_scale);
        draw_pixel_text_shadowed(rt->dib_pixels, w, h, rt->cfg.title,
                                 center_x - title_w / 2, 60 * scale,
                                 title_scale, VANILLA_COLOR_WHITE);

        /* Optional cause of death at gui_y = 85 */
        if (rt->cfg.cause[0] != L'\0') {
            int cause_w = measure_pixel_text_w(rt->cfg.cause, scale);
            draw_pixel_text_shadowed(rt->dib_pixels, w, h, rt->cfg.cause,
                                     center_x - cause_w / 2, 85 * scale,
                                     scale, VANILLA_COLOR_WHITE);
        }

        /* Score line at gui_y = 100 (prefix white + value yellow) */
        int pre_w = measure_pixel_text_w(rt->cfg.score_prefix, scale);
        int val_w = measure_pixel_text_w(rt->cfg.score_value, scale);
        int total_score_w = pre_w + val_w;
        int score_x = center_x - total_score_w / 2;
        int score_y = 100 * scale;
        draw_pixel_text_shadowed(rt->dib_pixels, w, h, rt->cfg.score_prefix,
                                 score_x, score_y, scale, VANILLA_COLOR_WHITE);
        draw_pixel_text_shadowed(rt->dib_pixels, w, h, rt->cfg.score_value,
                                 score_x + pre_w, score_y, scale, VANILLA_COLOR_YELLOW);

        /* Button labels centered inside 200x20 disabled stone buttons */
        int b1_w = measure_pixel_text_w(rt->cfg.btn_respawn, scale);
        draw_pixel_text_shadowed(rt->dib_pixels, w, h, rt->cfg.btn_respawn,
                                 btn_px_x + (btn_px_w - b1_w) / 2,
                                 btn1_px_y + (btn_px_h - 7 * scale) / 2,
                                 scale, VANILLA_COLOR_BTN_DISABLED);

        int b2_w = measure_pixel_text_w(rt->cfg.btn_title, scale);
        draw_pixel_text_shadowed(rt->dib_pixels, w, h, rt->cfg.btn_title,
                                 btn_px_x + (btn_px_w - b2_w) / 2,
                                 btn2_px_y + (btn_px_h - 7 * scale) / 2,
                                 scale, VANILLA_COLOR_BTN_DISABLED);
    } else {
        HFONT title_font = create_overlay_gdi_font(18 * scale, 1);
        HFONT body_font  = create_overlay_gdi_font(10 * scale, 0);

        if (title_font) {
            int th = 0;
            int tw = measure_gdi_text_w(rt->mem_dc, title_font, rt->cfg.title, &th);
            draw_gdi_text_shadowed(rt->mem_dc, rt->dib_pixels, w, h, title_font, rt->cfg.title,
                                   center_x - tw / 2, 58 * scale, scale * 2, VANILLA_COLOR_WHITE);
        }
        if (body_font) {
            if (rt->cfg.cause[0] != L'\0') {
                int ch = 0;
                int cw = measure_gdi_text_w(rt->mem_dc, body_font, rt->cfg.cause, &ch);
                draw_gdi_text_shadowed(rt->mem_dc, rt->dib_pixels, w, h, body_font, rt->cfg.cause,
                                       center_x - cw / 2, 84 * scale, scale, VANILLA_COLOR_WHITE);
            }
            int pre_h = 0, val_h = 0;
            int pre_w = measure_gdi_text_w(rt->mem_dc, body_font, rt->cfg.score_prefix, &pre_h);
            int val_w = measure_gdi_text_w(rt->mem_dc, body_font, rt->cfg.score_value, &val_h);
            int score_x = center_x - (pre_w + val_w) / 2;
            int score_y = 99 * scale;
            draw_gdi_text_shadowed(rt->mem_dc, rt->dib_pixels, w, h, body_font, rt->cfg.score_prefix,
                                   score_x, score_y, scale, VANILLA_COLOR_WHITE);
            draw_gdi_text_shadowed(rt->mem_dc, rt->dib_pixels, w, h, body_font, rt->cfg.score_value,
                                   score_x + pre_w, score_y, scale, VANILLA_COLOR_YELLOW);

            int b1_h = 0;
            int b1_w = measure_gdi_text_w(rt->mem_dc, body_font, rt->cfg.btn_respawn, &b1_h);
            draw_gdi_text_shadowed(rt->mem_dc, rt->dib_pixels, w, h, body_font, rt->cfg.btn_respawn,
                                   btn_px_x + (btn_px_w - b1_w) / 2,
                                   btn1_px_y + (btn_px_h - b1_h) / 2,
                                   scale, VANILLA_COLOR_BTN_DISABLED);

            int b2_h = 0;
            int b2_w = measure_gdi_text_w(rt->mem_dc, body_font, rt->cfg.btn_title, &b2_h);
            draw_gdi_text_shadowed(rt->mem_dc, rt->dib_pixels, w, h, body_font, rt->cfg.btn_title,
                                   btn_px_x + (btn_px_w - b2_w) / 2,
                                   btn2_px_y + (btn_px_h - b2_h) / 2,
                                   scale, VANILLA_COLOR_BTN_DISABLED);
        }

        if (title_font) DeleteObject(title_font);
        if (body_font) DeleteObject(body_font);
    }

    /* Update read-only diagnostic samples */
    InterlockedExchange(&g_sample_top_argb, (LONG)rt->dib_pixels[0]);
    InterlockedExchange(&g_sample_bottom_argb, (LONG)rt->dib_pixels[(size_t)(h - 1) * (size_t)w]);
    {
        int sx = btn_px_x + 2 * scale;
        int sy = btn1_px_y + 2 * scale;
        if (sx >= 0 && sx < w && sy >= 0 && sy < h) {
            InterlockedExchange(&g_sample_button_argb, (LONG)rt->dib_pixels[(size_t)sy * (size_t)w + (size_t)sx]);
        }
    }
    InterlockedIncrement(&g_render_count);
}

static void release_dib_surface(SporeOverlayRuntime *rt) {
    if (!rt) return;
    if (rt->mem_dc && rt->old_bitmap) {
        SelectObject(rt->mem_dc, rt->old_bitmap);
        rt->old_bitmap = NULL;
    }
    if (rt->dib_bitmap) {
        DeleteObject(rt->dib_bitmap);
        rt->dib_bitmap = NULL;
    }
    if (rt->mem_dc) {
        DeleteDC(rt->mem_dc);
        rt->mem_dc = NULL;
    }
    rt->dib_pixels = NULL;
}

static int ensure_dib_surface(SporeOverlayRuntime *rt, int w, int h) {
    if (rt->mem_dc && rt->dib_bitmap && rt->dib_pixels && rt->cur_w == w && rt->cur_h == h) {
        return 1;
    }
    release_dib_surface(rt);

    HDC screen_dc = GetDC(NULL);
    if (!screen_dc) {
        return 0;
    }
    HDC mem_dc = CreateCompatibleDC(screen_dc);
    ReleaseDC(NULL, screen_dc);
    if (!mem_dc) {
        return 0;
    }

    BITMAPINFO bmi;
    memset(&bmi, 0, sizeof(bmi));
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = w;
    bmi.bmiHeader.biHeight = -h; /* top-down */
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    uint32_t *pixels = NULL;
    HBITMAP bmp = CreateDIBSection(mem_dc, &bmi, DIB_RGB_COLORS, (void **)&pixels, NULL, 0);
    if (!bmp || !pixels) {
        if (bmp) DeleteObject(bmp);
        DeleteDC(mem_dc);
        return 0;
    }
    HGDIOBJ old_bmp = SelectObject(mem_dc, bmp);
    rt->mem_dc = mem_dc;
    rt->dib_bitmap = bmp;
    rt->old_bitmap = old_bmp;
    rt->dib_pixels = pixels;
    return 1;
}

typedef struct {
    DWORD pid;
    HWND best_glfw;
    HWND best_any;
    LONG best_area;
} EnumTargetCtx;

static BOOL CALLBACK enum_process_window_proc(HWND hwnd, LPARAM lparam) {
    EnumTargetCtx *ctx = (EnumTargetCtx *)lparam;
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != ctx->pid) {
        return TRUE;
    }
    if (!IsWindowVisible(hwnd)) {
        return TRUE;
    }
    wchar_t cls[64];
    cls[0] = L'\0';
    GetClassNameW(hwnd, cls, 64);
    if (wcscmp(cls, SPORE_OVERLAY_CLASS_NAME) == 0) {
        return TRUE;
    }
    if (wcscmp(cls, L"GLFW30") == 0) {
        ctx->best_glfw = hwnd;
        return FALSE;
    }
    if (GetWindow(hwnd, GW_OWNER) == NULL) {
        RECT r;
        if (GetClientRect(hwnd, &r)) {
            LONG area = (r.right - r.left) * (r.bottom - r.top);
            if (area > ctx->best_area) {
                ctx->best_area = area;
                ctx->best_any = hwnd;
            }
        }
    }
    return TRUE;
}

static HWND find_process_mc_window(int prefer_glfw_only) {
    EnumTargetCtx ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.pid = GetCurrentProcessId();
    EnumWindows(enum_process_window_proc, (LPARAM)&ctx);
    if (ctx.best_glfw) {
        return ctx.best_glfw;
    }
    return prefer_glfw_only ? NULL : ctx.best_any;
}

static int window_is_glfw_class(HWND hwnd) {
    wchar_t cls[64];
    if (!hwnd || !IsWindow(hwnd)) {
        return 0;
    }
    cls[0] = L'\0';
    if (GetClassNameW(hwnd, cls, 64) <= 0) {
        return 0;
    }
    return wcscmp(cls, L"GLFW30") == 0;
}

static void resolve_fallback_rect_for_target(HWND target, int *out_x, int *out_y, int *out_w, int *out_h) {
    int work_l = 0;
    int work_t = 0;
    int work_w = GetSystemMetrics(SM_CXSCREEN);
    int work_h = GetSystemMetrics(SM_CYSCREEN);
    if (work_w <= 0) work_w = 1280;
    if (work_h <= 0) work_h = 720;

    HMONITOR hmon = MonitorFromWindow(target, MONITOR_DEFAULTTONEAREST);
    if (hmon) {
        MONITORINFO mi;
        memset(&mi, 0, sizeof(mi));
        mi.cbSize = sizeof(mi);
        if (GetMonitorInfoW(hmon, &mi)) {
            int mw = mi.rcWork.right - mi.rcWork.left;
            int mh = mi.rcWork.bottom - mi.rcWork.top;
            if (mw > 0 && mh > 0) {
                work_l = mi.rcWork.left;
                work_t = mi.rcWork.top;
                work_w = mw;
                work_h = mh;
            }
        }
    }

    int w = 854;
    int h = 480;
    WINDOWPLACEMENT wp;
    memset(&wp, 0, sizeof(wp));
    wp.length = sizeof(wp);
    if (target && IsWindow(target) && GetWindowPlacement(target, &wp)) {
        int outer_w = wp.rcNormalPosition.right - wp.rcNormalPosition.left;
        int outer_h = wp.rcNormalPosition.bottom - wp.rcNormalPosition.top;
        DWORD style = (DWORD)GetWindowLongPtrW(target, GWL_STYLE);
        DWORD ex_style = (DWORD)GetWindowLongPtrW(target, GWL_EXSTYLE);
        DWORD clean_style = style & ~(DWORD)(WS_MINIMIZE | WS_MAXIMIZE | WS_VISIBLE | WS_DISABLED);
        RECT frame;
        frame.left = 0;
        frame.top = 0;
        frame.right = 0;
        frame.bottom = 0;
        int client_w = outer_w;
        int client_h = outer_h;
        if (AdjustWindowRectEx(&frame, clean_style, FALSE, ex_style)) {
            client_w = outer_w - (frame.right - frame.left);
            client_h = outer_h - (frame.bottom - frame.top);
        }
        if (client_w >= 320 && client_h >= 240) {
            w = client_w;
            h = client_h;
        }
    }

    if (w > work_w) w = work_w;
    if (h > work_h) h = work_h;
    if (w < 320 && work_w >= 320) w = 320;
    if (h < 240 && work_h >= 240) h = 240;

    *out_x = work_l + (work_w - w) / 2;
    *out_y = work_t + (work_h - h) / 2;
    *out_w = w;
    *out_h = h;
}

static void sync_overlay_always_topmost(SporeOverlayRuntime *rt, int x, int y, int w, int h, int moved_or_resized) {
    HWND overlay = rt->overlay_hwnd;
    LONG_PTR ex = GetWindowLongPtrW(overlay, GWL_EXSTYLE);
    int visible_now = IsWindowVisible(overlay) ? 1 : 0;
    int topmost_now = (ex & WS_EX_TOPMOST) != 0;

    /* Always intercept mouse input (never WS_EX_TRANSPARENT) and keep WS_EX_TOPMOST. */
    if ((ex & WS_EX_TRANSPARENT) != 0) {
        SetWindowLongPtrW(overlay, GWL_EXSTYLE, (ex & ~WS_EX_TRANSPARENT) | WS_EX_TOPMOST);
        topmost_now = 0;
    }

    /* Check if any visible non-degenerate window slipped above the overlay in Z-order. */
    int occluded_by_other = 0;
    HWND prev = GetWindow(overlay, GW_HWNDPREV);
    while (prev != NULL) {
        if (IsWindowVisible(prev) && !IsIconic(prev)) {
            RECT pr;
            if (GetWindowRect(prev, &pr)
                && (pr.right - pr.left) > 1
                && (pr.bottom - pr.top) > 1) {
                occluded_by_other = 1;
                break;
            }
        }
        prev = GetWindow(prev, GW_HWNDPREV);
    }

    ULONGLONG now = GetTickCount64();
    int need_reassert = (!topmost_now || !visible_now || !rt->is_visible || moved_or_resized);
    if (!need_reassert && occluded_by_other) {
        /* Throttle Z-order re-assertion at 100ms when another topmost/system window exists
         * to keep CPU usage negligible while still re-taking Z-top over competing topmost windows.
         */
        if (now - rt->last_topmost_assert_tick >= 100u) {
            need_reassert = 1;
        }
    }

    if (need_reassert) {
        SetWindowPos(overlay, HWND_TOPMOST, x, y, w, h,
                     SWP_NOACTIVATE | SWP_SHOWWINDOW);
        rt->last_topmost_assert_tick = now;
        rt->is_visible = IsWindowVisible(overlay) ? 1 : 0;
    }
}

static void sync_overlay_to_target(SporeOverlayRuntime *rt) {
    if (!rt) {
        return;
    }
    HWND target = rt->cfg.target_hwnd;
    if (!target || !IsWindow(target)) {
        if (rt->cfg.target_was_glfw) {
            HWND rediscovered = find_process_mc_window(1);
            if (rediscovered && IsWindow(rediscovered)) {
                rt->cfg.target_hwnd = rediscovered;
                rt->missing_target_since = 0;
                target = rediscovered;
            } else {
                ULONGLONG now = GetTickCount64();
                if (rt->missing_target_since == 0) {
                    rt->missing_target_since = now;
                    /* Keep overlay visible during brief GLFW window recreation (e.g. F11 fullscreen). */
                    return;
                }
                if (now - rt->missing_target_since < 500u) {
                    return;
                }
            }
        }
        /* Target window is gone (manual close X / Alt+F4 / shutdown) -> cleanly terminate overlay. */
        rt->closing = 1;
        InterlockedExchange(&g_overlay_visible, 0);
        if (rt->overlay_hwnd) {
            DestroyWindow(rt->overlay_hwnd);
        } else {
            PostQuitMessage(0);
        }
        return;
    }

    rt->missing_target_since = 0;

    int x = 0;
    int y = 0;
    int w = 0;
    int h = 0;
    int target_live_rect = 0;

    if (IsWindowVisible(target) && !IsIconic(target)) {
        RECT rc;
        if (GetClientRect(target, &rc)) {
            int cw = rc.right - rc.left;
            int ch = rc.bottom - rc.top;
            if (cw > 0 && ch > 0) {
                POINT pt;
                pt.x = 0;
                pt.y = 0;
                if (ClientToScreen(target, &pt)) {
                    x = pt.x;
                    y = pt.y;
                    w = cw;
                    h = ch;
                    target_live_rect = 1;
                }
            }
        }
    }

    if (target_live_rect) {
        rt->last_valid_x = x;
        rt->last_valid_y = y;
        rt->last_valid_w = w;
        rt->last_valid_h = h;
        rt->has_last_valid_rect = 1;
    } else {
        /* Target is minimized, hidden, or zero-sized:
         * NEVER hide the overlay — retain the last valid client area position & size
         * (or a centered fallback rect on the target monitor if already minimized when armed).
         */
        if (!rt->has_last_valid_rect) {
            resolve_fallback_rect_for_target(
                target,
                &rt->last_valid_x, &rt->last_valid_y,
                &rt->last_valid_w, &rt->last_valid_h
            );
            rt->has_last_valid_rect = 1;
        }
        x = rt->last_valid_x;
        y = rt->last_valid_y;
        w = rt->last_valid_w;
        h = rt->last_valid_h;
    }

    int resized = (!rt->has_rendered || w != rt->cur_w || h != rt->cur_h);
    int moved = (x != rt->cur_x || y != rt->cur_y);

    if (resized) {
        if (!ensure_dib_surface(rt, w, h)) {
            return;
        }
        render_vanilla_death_screen(rt, w, h);
    }

    if (rt->fallback_direct_dc) {
        /* Emergency direct-DC fallback (md Section 4): paint straight to screen DC at (x, y)
         * so it continues painting even if target is minimized.
         */
        HDC screen_dc = GetDC(NULL);
        if (screen_dc) {
            BitBlt(screen_dc, x, y, w, h, rt->mem_dc, 0, 0, SRCCOPY);
            ReleaseDC(NULL, screen_dc);
            rt->cur_x = x;
            rt->cur_y = y;
            rt->cur_w = w;
            rt->cur_h = h;
            rt->has_rendered = 1;
            rt->is_visible = 1;
            InterlockedExchange(&g_overlay_width, w);
            InterlockedExchange(&g_overlay_height, h);
            InterlockedExchange(&g_overlay_visible, 1);
        }
        return;
    }

    int visible_now = IsWindowVisible(rt->overlay_hwnd) ? 1 : 0;
    if (resized || !rt->is_visible || !visible_now) {
        POINT pt_dst;
        SIZE sz;
        POINT pt_src;
        BLENDFUNCTION bf;
        pt_dst.x = x;
        pt_dst.y = y;
        sz.cx = w;
        sz.cy = h;
        pt_src.x = 0;
        pt_src.y = 0;
        bf.BlendOp = AC_SRC_OVER;
        bf.BlendFlags = 0;
        bf.SourceConstantAlpha = 255;
        bf.AlphaFormat = AC_SRC_ALPHA;

        HDC screen_dc = GetDC(NULL);
        if (screen_dc) {
            UpdateLayeredWindow(rt->overlay_hwnd, screen_dc, &pt_dst, &sz,
                                rt->mem_dc, &pt_src, 0, &bf, ULW_ALPHA);
            ReleaseDC(NULL, screen_dc);
        }
    }

    sync_overlay_always_topmost(rt, x, y, w, h, moved || resized);

    rt->cur_x = x;
    rt->cur_y = y;
    rt->cur_w = w;
    rt->cur_h = h;
    rt->has_rendered = 1;

    InterlockedExchange(&g_overlay_width, w);
    InterlockedExchange(&g_overlay_height, h);
    InterlockedExchange(&g_overlay_visible, IsWindowVisible(rt->overlay_hwnd) ? 1 : 0);
}

static LRESULT CALLBACK overlay_wnd_proc(HWND hwnd, UINT msg, WPARAM wparam, LPARAM lparam) {
    SporeOverlayRuntime *rt = (SporeOverlayRuntime *)GetWindowLongPtrW(hwnd, GWLP_USERDATA);
    switch (msg) {
        case WM_NCCREATE: {
            CREATESTRUCTW *cs = (CREATESTRUCTW *)lparam;
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, (LONG_PTR)cs->lpCreateParams);
            return TRUE;
        }
        case WM_MOUSEACTIVATE:
            return MA_NOACTIVATE;
        case WM_NCHITTEST:
            return HTCLIENT;
        case WM_SETCURSOR:
            SetCursor(LoadCursorW(NULL, IDC_ARROW));
            return TRUE;
        case WM_ERASEBKGND:
            return 1;
        case WM_WINDOWPOSCHANGING: {
            if (rt && !rt->closing && rt->has_rendered && lparam) {
                WINDOWPOS *wp = (WINDOWPOS *)lparam;
                /* Resist external ShowWindow(SW_HIDE) or Win+D hide attempts. */
                if (wp->flags & SWP_HIDEWINDOW) {
                    wp->flags &= ~SWP_HIDEWINDOW;
                    wp->flags |= SWP_SHOWWINDOW;
                }
                /* Resist external Z-order demotion below HWND_TOPMOST. */
                if (!(wp->flags & SWP_NOZORDER) && wp->hwndInsertAfter != HWND_TOPMOST) {
                    wp->hwndInsertAfter = HWND_TOPMOST;
                }
            }
            return 0;
        }
        case WM_SYSCOMMAND: {
            UINT cmd = (UINT)(wparam & 0xFFF0u);
            if (rt && !rt->closing && (cmd == SC_MINIMIZE || cmd == SC_CLOSE)) {
                return 0;
            }
            return DefWindowProcW(hwnd, msg, wparam, lparam);
        }
        case WM_CLOSE:
            /* Irreversible while target window lives: ignore external WM_CLOSE. */
            if (rt && !rt->closing && rt->cfg.target_hwnd && IsWindow(rt->cfg.target_hwnd)) {
                return 0;
            }
            DestroyWindow(hwnd);
            return 0;
        case WM_TIMER:
            if (wparam == SPORE_OVERLAY_TIMER_ID && rt) {
                sync_overlay_to_target(rt);
            }
            return 0;
        case WM_DESTROY:
            KillTimer(hwnd, SPORE_OVERLAY_TIMER_ID);
            if (rt) {
                rt->overlay_hwnd = NULL;
                rt->is_visible = 0;
            }
            InterlockedExchange64(&g_overlay_hwnd_val, 0);
            InterlockedExchange(&g_overlay_visible, 0);
            PostQuitMessage(0);
            return 0;
        default:
            return DefWindowProcW(hwnd, msg, wparam, lparam);
    }
}

static DWORD WINAPI overlay_thread_main(LPVOID param) {
    SporeOverlayRuntime *rt = (SporeOverlayRuntime *)param;
    if (!rt) {
        return 0;
    }

    if (!rt->cfg.target_hwnd || !IsWindow(rt->cfg.target_hwnd)) {
        rt->cfg.target_hwnd = find_process_mc_window(0);
        if (rt->cfg.target_hwnd) {
            rt->cfg.target_was_glfw = window_is_glfw_class(rt->cfg.target_hwnd);
        }
    }

    HINSTANCE hinst = GetModuleHandleW(NULL);
    WNDCLASSEXW wc;
    memset(&wc, 0, sizeof(wc));
    wc.cbSize = sizeof(wc);
    wc.lpfnWndProc = overlay_wnd_proc;
    wc.hInstance = hinst;
    wc.hCursor = LoadCursorW(NULL, IDC_ARROW);
    wc.lpszClassName = SPORE_OVERLAY_CLASS_NAME;
    RegisterClassExW(&wc);

    /* Always-on-top persistent layered overlay (no WS_EX_TRANSPARENT):
     * - Stays WS_EX_TOPMOST above all normal Windows windows even when MC is minimized/hidden
     * - Intercepts mouse clicks unconditionally within the overlay bounds
     * - Leaves MC window title bar uncovered when windowed so manual close X / Alt+F4 work
     * - Does not appear in taskbar or Alt-Tab switcher (WS_EX_TOOLWINDOW)
     * - Independent hwndParent=NULL avoids cross-thread input deadlock
     */
    DWORD ex_style = WS_EX_TOPMOST | WS_EX_LAYERED | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE;
    HWND overlay = CreateWindowExW(
        ex_style,
        SPORE_OVERLAY_CLASS_NAME,
        L"",
        WS_POPUP,
        0, 0, 1, 1,
        NULL,
        NULL,
        hinst,
        rt
    );

    if (overlay) {
        rt->overlay_hwnd = overlay;
        InterlockedExchange64(&g_overlay_hwnd_val, (LONG64)(uintptr_t)overlay);
        InterlockedExchange(&g_overlay_created, 1);
        sync_overlay_to_target(rt);
        SetTimer(overlay, SPORE_OVERLAY_TIMER_ID, SPORE_OVERLAY_POLL_MS, NULL);

        MSG msg;
        while (GetMessageW(&msg, NULL, 0, 0) > 0) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    } else {
        /* Emergency fallback: direct DC paint loop (md Section 4) */
        rt->fallback_direct_dc = 1;
        InterlockedExchange(&g_fallback_direct_dc, 1);
        while (rt->cfg.target_hwnd && IsWindow(rt->cfg.target_hwnd)) {
            sync_overlay_to_target(rt);
            Sleep(SPORE_OVERLAY_POLL_MS);
        }
        InterlockedExchange(&g_overlay_visible, 0);
    }

    release_dib_surface(rt);
    if (rt->cfg.btn_tex_argb) {
        free(rt->cfg.btn_tex_argb);
        rt->cfg.btn_tex_argb = NULL;
    }
    free(rt);
    return 0;
}

static void copy_jstring_or_default(JNIEnv *env, jstring jstr, wchar_t *dst, size_t dst_cap, const wchar_t *fallback) {
    if (!dst || dst_cap == 0) {
        return;
    }
    dst[0] = L'\0';
    if (env && jstr) {
        jsize len = (*env)->GetStringLength(env, jstr);
        if (len > 0) {
            const jchar *chars = (*env)->GetStringChars(env, jstr, NULL);
            if (chars) {
                size_t to_copy = (size_t)len;
                if (to_copy >= dst_cap) {
                    to_copy = dst_cap - 1;
                }
                memcpy(dst, chars, to_copy * sizeof(wchar_t));
                dst[to_copy] = L'\0';
                (*env)->ReleaseStringChars(env, jstr, chars);
                return;
            }
        }
    }
    if (fallback) {
        wcsncpy(dst, fallback, dst_cap - 1);
        dst[dst_cap - 1] = L'\0';
    }
}

JNIEXPORT jboolean JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_isNativeOverlayAvailable0(JNIEnv *env, jclass owner) {
    (void)env;
    (void)owner;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_armPermanentDeathOverlay0(
    JNIEnv *env, jclass owner,
    jlong target_hwnd,
    jint initial_gui_scale,
    jint configured_scale,
    jboolean force_unicode,
    jstring title,
    jstring cause,
    jstring score_prefix,
    jstring score_value,
    jstring btn_respawn,
    jstring btn_title,
    jintArray btn_tex_argb,
    jint btn_tex_w,
    jint btn_tex_h
) {
    (void)owner;
    if (InterlockedCompareExchange(&g_armed, 1, 0) != 0) {
        /* Already permanently armed: irreversible no-op returning true */
        return JNI_TRUE;
    }

    SporeOverlayRuntime *rt = (SporeOverlayRuntime *)calloc(1, sizeof(SporeOverlayRuntime));
    if (!rt) {
        InterlockedExchange(&g_armed, 0);
        return JNI_FALSE;
    }

    rt->cfg.target_hwnd = (HWND)(uintptr_t)target_hwnd;
    rt->cfg.target_was_glfw = (target_hwnd == 0) ? 1 : window_is_glfw_class(rt->cfg.target_hwnd);
    rt->cfg.initial_gui_scale = (int)initial_gui_scale;
    rt->cfg.configured_scale = (int)configured_scale;
    rt->cfg.force_unicode = force_unicode ? 1 : 0;

    copy_jstring_or_default(env, title, rt->cfg.title, SPORE_TEXT_MAX_LEN, L"You Died!");
    copy_jstring_or_default(env, cause, rt->cfg.cause, SPORE_TEXT_MAX_LEN, L"");
    copy_jstring_or_default(env, score_prefix, rt->cfg.score_prefix, SPORE_TEXT_MAX_LEN, L"Score: ");
    copy_jstring_or_default(env, score_value, rt->cfg.score_value, SPORE_TEXT_MAX_LEN, L"0");
    copy_jstring_or_default(env, btn_respawn, rt->cfg.btn_respawn, SPORE_TEXT_MAX_LEN, L"Respawn");
    copy_jstring_or_default(env, btn_title, rt->cfg.btn_title, SPORE_TEXT_MAX_LEN, L"Title Screen");

    if (env && btn_tex_argb && btn_tex_w > 0 && btn_tex_h > 0) {
        size_t expected = (size_t)btn_tex_w * (size_t)btn_tex_h;
        jsize arr_len = (*env)->GetArrayLength(env, btn_tex_argb);
        if (expected > 0 && expected <= SPORE_MAX_BTN_PIXELS && (size_t)arr_len >= expected) {
            uint32_t *buf = (uint32_t *)malloc(expected * sizeof(uint32_t));
            if (buf) {
                (*env)->GetIntArrayRegion(env, btn_tex_argb, 0, (jsize)expected, (jint *)buf);
                if (!(*env)->ExceptionCheck(env)) {
                    rt->cfg.btn_tex_argb = buf;
                    rt->cfg.btn_tex_w = (int)btn_tex_w;
                    rt->cfg.btn_tex_h = (int)btn_tex_h;
                } else {
                    (*env)->ExceptionClear(env);
                    free(buf);
                }
            }
        }
    }

    HANDLE thread = CreateThread(NULL, 0, overlay_thread_main, rt, 0, NULL);
    if (!thread) {
        if (rt->cfg.btn_tex_argb) {
            free(rt->cfg.btn_tex_argb);
        }
        free(rt);
        InterlockedExchange(&g_armed, 0);
        return JNI_FALSE;
    }
    CloseHandle(thread);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_isPermanentDeathArmed0(JNIEnv *env, jclass owner) {
    (void)env;
    (void)owner;
    return InterlockedCompareExchange(&g_armed, 0, 0) != 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_getOverlayHwnd0(JNIEnv *env, jclass owner) {
    (void)env;
    (void)owner;
    return (jlong)InterlockedCompareExchange64(&g_overlay_hwnd_val, 0, 0);
}

JNIEXPORT jint JNICALL
Java_com_Harbinger_Spore_Core_utils_Win32DeathOverlayBridge_getOverlayStateSnapshot0(
    JNIEnv *env, jclass owner, jintArray out_metrics
) {
    (void)owner;
    if (!env || !out_metrics) {
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, out_metrics);
    if (len < SPORE_METRICS_COUNT) {
        return 0;
    }
    jint metrics[SPORE_METRICS_COUNT];
    metrics[0] = (jint)InterlockedCompareExchange(&g_armed, 0, 0);
    metrics[1] = (jint)InterlockedCompareExchange(&g_overlay_created, 0, 0);
    metrics[2] = (jint)InterlockedCompareExchange(&g_overlay_visible, 0, 0);
    metrics[3] = (jint)InterlockedCompareExchange(&g_overlay_width, 0, 0);
    metrics[4] = (jint)InterlockedCompareExchange(&g_overlay_height, 0, 0);
    metrics[5] = (jint)InterlockedCompareExchange(&g_render_count, 0, 0);
    metrics[6] = (jint)InterlockedCompareExchange(&g_fallback_direct_dc, 0, 0);
    metrics[7] = (jint)InterlockedCompareExchange(&g_sample_top_argb, 0, 0);
    metrics[8] = (jint)InterlockedCompareExchange(&g_sample_bottom_argb, 0, 0);
    metrics[9] = (jint)InterlockedCompareExchange(&g_sample_button_argb, 0, 0);
    (*env)->SetIntArrayRegion(env, out_metrics, 0, SPORE_METRICS_COUNT, metrics);
    return SPORE_METRICS_COUNT;
}
