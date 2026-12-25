"""nvnCommandBufferDrawTexture (TMNT's black screen): the Vulkan host draws the textured rectangle its MonoGame/Paris engine draws video, menu and
sprites through, as upstream seedds/nxnative does for Streets of Rage 4. The C harness checks the two pure pieces of the executor (gfx_vk_exec_draws.inc):
draw_tex_rect clips the destination rect to its target and the game's scissor, and draw_tex_params builds the fragment shader's push constants. The
Python checks assert the handler, op, payload and walker case are all in place, so the call no longer hits the unimplemented-function stub.
Crash fix (2026-12-09, TMNT's first video frame): vk_tex_by_id returns the presence-only sentinel (vkimg_t *)1, never an image; draw_tex read
im->samples off it and faulted at 0x41 (samples sits at offset 0x40 in vkimg_t). The image must come from vk_tex(t), as here and in the pass code."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import csrc  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]


HEAD = r'''
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan_core.h>
#include <assert.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
typedef struct { float x0, y0, x1, y1; } NVNdrawTextureRegion;
typedef struct { uint64_t h; NVNdrawTextureRegion d, s; } p_draw_tex;
@FN@
int main(void) {
    VkRect2D r; float pc[6];
    // upstream's recorded_draw_texture fixture: a flipped destination rect (7.25, 5.25) -> (1.25, 1.25) on an 8x6 target, scissor (2, 0, 4, 6)
    NVNdrawTextureRegion d = {7.25f, 5.25f, 1.25f, 1.25f}, s = {0.75f, 0.5f, 3.75f, 2.5f};
    VkRect2D sc = {{2, 0}, {4, 6}};
    r = draw_tex_rect(&d, (VkExtent2D){8, 6}, &sc);
    assert(r.offset.x == 2 && r.offset.y == 1 && r.extent.width == 4 && r.extent.height == 4);
    r = draw_tex_rect(&d, (VkExtent2D){8, 6}, NULL);
    assert(r.offset.x == 1 && r.offset.y == 1 && r.extent.width == 6 && r.extent.height == 4);
    // a whole-pixel rect, a rect off the left and top, a rect fully outside, and a scissor that excludes everything
    NVNdrawTextureRegion whole = {10, 20, 50, 60};
    r = draw_tex_rect(&whole, (VkExtent2D){1280, 720}, NULL);
    assert(r.offset.x == 10 && r.offset.y == 20 && r.extent.width == 40 && r.extent.height == 40);
    NVNdrawTextureRegion off = {-5, -5, 10, 10};
    r = draw_tex_rect(&off, (VkExtent2D){8, 6}, NULL);
    assert(r.offset.x == 0 && r.offset.y == 0 && r.extent.width == 8 && r.extent.height == 6);
    NVNdrawTextureRegion out = {100, 100, 200, 200};
    r = draw_tex_rect(&out, (VkExtent2D){8, 6}, NULL);
    assert(r.offset.x == 0 && r.offset.y == 0 && r.extent.width == 0 && r.extent.height == 0);
    VkRect2D far = {{100, 100}, {4, 4}};
    r = draw_tex_rect(&whole, (VkExtent2D){1280, 720}, &far);
    assert(r.extent.width == 0 && r.extent.height == 0);
    // pixel-center rounding: a rect from 0.25 to 1.75 covers pixels 0 and 1
    NVNdrawTextureRegion frac = {0.25f, 0.25f, 1.75f, 1.75f};
    r = draw_tex_rect(&frac, (VkExtent2D){8, 6}, NULL);
    assert(r.offset.x == 0 && r.offset.y == 0 && r.extent.width == 2 && r.extent.height == 2);
    // push constants: the fixture's flipped destination inverts the mapping (texels per pixel -0.5), a plain rect scales up
    p_draw_tex rec = {0, d, s};
    draw_tex_params(&rec, pc);
    assert(pc[0] == 7.25f && pc[1] == 5.25f && pc[2] == 0.75f && pc[3] == 0.5f && pc[4] == -0.5f && pc[5] == -0.5f);
    p_draw_tex plain = {0, {0, 0, 4, 3}, {0, 0, 8, 6}};
    draw_tex_params(&plain, pc);
    assert(pc[0] == 0 && pc[1] == 0 && pc[2] == 0 && pc[3] == 0 && pc[4] == 2.0f && pc[5] == 2.0f);
    return 0;
}
'''


def build_and_run(code, tag):
    with tempfile.TemporaryDirectory(prefix='nx2a_draw_tex_') as d:
        c = Path(d) / f'{tag}.c'; c.write_text(code, encoding='utf-8')
        exe = Path(d) / (f'{tag}.exe' if shutil.which('cc').lower().endswith('.exe') else tag)
        subprocess.run(['cc', '-std=gnu11', '-O1', '-Wall', '-Wextra', '-Werror', '-Wno-missing-field-initializers',
                        '-I', str(ROOT / 'nxnative/dm/third_party/vulkan-headers/include'), '-o', str(exe), str(c), '-lm'], check=True)
        return subprocess.run([str(exe)], capture_output=True, text=True)


@unittest.skipUnless(shutil.which('cc'), 'host C compiler required')
class DrawTextureRect(unittest.TestCase):
    def test_rect_and_params(self):
        unit = csrc.unit(ROOT / 'nxnative/dm/android/gfx_vk_exec.c')
        rect = csrc.function(unit, 'static VkRect2D draw_tex_rect(')
        params = csrc.function(unit, 'static void draw_tex_params(')
        r = build_and_run(HEAD.replace('@FN@', rect + '\n' + params), 'draw_tex')
        self.assertEqual(r.returncode, 0, r.stderr + r.stdout)


class DrawTextureWiring(unittest.TestCase):
    def test_handler_op_and_dispatch(self):
        nvn_h = (ROOT / 'nxnative/dm/gfx/nvn/include/nvn.h').read_text(encoding='utf-8')
        self.assertIn('float x0, y0, x1, y1;', nvn_h, 'NVNdrawTextureRegion is still opaque: the handler cannot read the regions')
        obj = (ROOT / 'nxnative/dm/gfx/nvn/nvn_obj.h').read_text(encoding='utf-8')
        self.assertIn('OP_DRAW_TEX', obj)
        self.assertIn('typedef struct { uint64_t h; NVNdrawTextureRegion d, s; } p_draw_tex;', obj)
        hle = (ROOT / 'nxnative/dm/gfx/nvn/hle_nvn.c').read_text(encoding='utf-8')
        self.assertIn('NVN(nvnCommandBufferDrawTexture, void, NVNcommandBuffer *c, NVNtextureHandle h, const NVNdrawTextureRegion *d, const NVNdrawTextureRegion *s)', hle)
        self.assertIn('OP_DRAW_TEX, p_draw_tex', hle)
        walker = (ROOT / 'nxnative/dm/android/gfx_vk_exec_walker.inc').read_text(encoding='utf-8')
        self.assertIn('case OP_DRAW_TEX:', walker)
        self.assertIn('draw_tex((const p_draw_tex *)a)', walker)
        draws = (ROOT / 'nxnative/dm/android/gfx_vk_exec_draws.inc').read_text(encoding='utf-8')
        self.assertIn('static void draw_tex(const p_draw_tex *c)', draws)
        self.assertIn('"drawtex_vert.spv.h"', draws)
        self.assertIn('"drawtex_frag.spv.h"', draws)
        self.assertTrue((ROOT / 'nxnative/dm/android/shaders/drawtex.vert').exists())
        self.assertTrue((ROOT / 'nxnative/dm/android/shaders/drawtex.frag').exists())

    def test_image_comes_from_vk_tex_not_the_lookup_sentinel(self):
        # vk_tex_by_id returns the presence-only sentinel (vkimg_t *)1: reading im->samples off it faulted at 0x41 on TMNT's first video frame
        # (samples is at offset 0x40 in vkimg_t). draw_tex must resolve the real image with vk_tex(t) and never dereference the lookup's return.
        draws = (ROOT / 'nxnative/dm/android/gfx_vk_exec_draws.inc').read_text(encoding='utf-8')
        body = draws[draws.index('static void draw_tex(const p_draw_tex *c)'):]   # draw_tex is the last function in the file
        self.assertNotIn('vkimg_t *im = vk_tex_by_id', body)
        self.assertIn('vkimg_t *im = vk_tex(t);', body)
        self.assertIn('if (!im || im->samples > 1)', body)
