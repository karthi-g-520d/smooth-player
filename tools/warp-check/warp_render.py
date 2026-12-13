"""Renders warp.frag on Mesa llvmpipe (GLES 3.1, EGL surfaceless) for one frame pair and scores it against the true
in-between frame. With SELECT set to vector_select.comp, the per-pixel vector selection runs first and the warp samples
its output, as on the device; without it the warp samples the block field. Usage: warp_render.py shader.frag a.rgb
b.rgb truth.rgb field.f32 cols rows width height divisor t out_prefix. Prints the mean absolute error (0..255) over the
whole frame, and the mean, p99 and count of pixels over 32 around the moving area, and saves 3x crops of that area."""
import ctypes, os, sys
os.environ.setdefault("PYOPENGL_PLATFORM", "egl")
os.environ.setdefault("EGL_PLATFORM", "surfaceless")
import numpy as np
from OpenGL import EGL, GLES3 as gl

shader, fa, fb, ft, ff = sys.argv[1:6]
cols, rows, W, H, div = map(int, sys.argv[6:11])
t = float(sys.argv[11]); prefix = sys.argv[12]

dpy = EGL.eglGetDisplay(EGL.EGL_DEFAULT_DISPLAY)
EGL.eglInitialize(dpy, None, None)
cfg = EGL.EGLConfig(); n = EGL.EGLint()
EGL.eglChooseConfig(dpy, (EGL.EGLint * 7)(EGL.EGL_SURFACE_TYPE, EGL.EGL_PBUFFER_BIT, EGL.EGL_RENDERABLE_TYPE,
                    0x40, EGL.EGL_NONE, 0, 0), ctypes.byref(cfg), 1, ctypes.byref(n))
EGL.eglBindAPI(EGL.EGL_OPENGL_ES_API)
ctx = EGL.eglCreateContext(dpy, cfg, EGL.EGL_NO_CONTEXT, (EGL.EGLint * 5)(0x3098, 3, 0x30FB, 1, EGL.EGL_NONE))
EGL.eglMakeCurrent(dpy, EGL.EGL_NO_SURFACE, EGL.EGL_NO_SURFACE, ctx)

here = os.path.dirname(os.path.abspath(__file__))
vert = open(os.path.join(here, "../../engine/impl/src/main/assets/shaders/quad.vert")).read()
frag = open(shader).read()
select_path = os.environ.get("SELECT")

def compile_(kind, src):
    s = gl.glCreateShader(kind); gl.glShaderSource(s, src); gl.glCompileShader(s)
    if not gl.glGetShaderiv(s, gl.GL_COMPILE_STATUS): sys.exit(gl.glGetShaderInfoLog(s).decode())
    return s
def link(frag_src):
    prog = gl.glCreateProgram()
    gl.glAttachShader(prog, compile_(gl.GL_VERTEX_SHADER, vert)); gl.glAttachShader(prog, compile_(gl.GL_FRAGMENT_SHADER, frag_src))
    gl.glLinkProgram(prog)
    if not gl.glGetProgramiv(prog, gl.GL_LINK_STATUS): sys.exit(gl.glGetProgramInfoLog(prog).decode())
    return prog
prog = link(frag)

def rgb(path):
    return np.fromfile(path, np.uint8).reshape(H, W, 3)

def tex(unit, data, internal, fmt, typ, w, h, filt):
    tid = gl.glGenTextures(1); gl.glActiveTexture(gl.GL_TEXTURE0 + unit); gl.glBindTexture(gl.GL_TEXTURE_2D, tid)
    gl.glTexImage2D(gl.GL_TEXTURE_2D, 0, internal, w, h, 0, fmt, typ, data)
    for p in (gl.GL_TEXTURE_MIN_FILTER, gl.GL_TEXTURE_MAG_FILTER): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, filt)
    for p in (gl.GL_TEXTURE_WRAP_S, gl.GL_TEXTURE_WRAP_T): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, gl.GL_CLAMP_TO_EDGE)
    return tid

gl.glPixelStorei(gl.GL_UNPACK_ALIGNMENT, 1)
A, B, T = rgb(fa), rgb(fb), rgb(ft)
rgba = lambda x: np.dstack([x, np.full(x.shape[:2], 255, np.uint8)])
# Rows go up top-down, so uv y = 0 is the top row and the field's y matches the frames'.
tex(0, rgba(A), gl.GL_RGBA8, gl.GL_RGBA, gl.GL_UNSIGNED_BYTE, W, H, gl.GL_LINEAR)
tex(1, rgba(B), gl.GL_RGBA8, gl.GL_RGBA, gl.GL_UNSIGNED_BYTE, W, H, gl.GL_LINEAR)
field = np.fromfile(ff, np.float32).reshape(rows, cols, 4)
tex(2, field.astype(np.float16), gl.GL_RGBA16F, gl.GL_RGBA, gl.GL_HALF_FLOAT, cols, rows, gl.GL_LINEAR)  # as on the device
tex(3, np.array([1.0], np.float32), gl.GL_R32F, gl.GL_RED, gl.GL_FLOAT, 1, 1, gl.GL_NEAREST)

def target(internal, w, h):
    fbo = gl.glGenFramebuffers(1); gl.glBindFramebuffer(gl.GL_FRAMEBUFFER, fbo)
    out = gl.glGenTextures(1); gl.glActiveTexture(gl.GL_TEXTURE5); gl.glBindTexture(gl.GL_TEXTURE_2D, out)
    gl.glTexStorage2D(gl.GL_TEXTURE_2D, 1, internal, w, h)
    for p in (gl.GL_TEXTURE_MIN_FILTER, gl.GL_TEXTURE_MAG_FILTER): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, gl.GL_LINEAR)
    for p in (gl.GL_TEXTURE_WRAP_S, gl.GL_TEXTURE_WRAP_T): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, gl.GL_CLAMP_TO_EDGE)
    gl.glFramebufferTexture2D(gl.GL_FRAMEBUFFER, gl.GL_COLOR_ATTACHMENT0, gl.GL_TEXTURE_2D, out, 0)
    gl.glViewport(0, 0, w, h)
    return out

quad = np.array([-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1], np.float32)
vao = gl.glGenVertexArrays(1); gl.glBindVertexArray(vao)
vbo = gl.glGenBuffers(1); gl.glBindBuffer(gl.GL_ARRAY_BUFFER, vbo)
gl.glBufferData(gl.GL_ARRAY_BUFFER, quad.nbytes, quad, gl.GL_STATIC_DRAW)
for loc, off in ((0, 0), (1, 8)):
    gl.glEnableVertexAttribArray(loc); gl.glVertexAttribPointer(loc, 2, gl.GL_FLOAT, False, 16, ctypes.c_void_p(off))

def common(program):
    gl.glUseProgram(program)
    gl.glUniformMatrix2fv(0, 1, False, np.array([1, 0, 0, 1], np.float32))
    gl.glUniformMatrix4fv(2, 1, False, np.eye(4, dtype=np.float32))
    gl.glUniform1f(6, t)

block = div * 8
field_scale = (W / (block * cols), H / (block * rows))
if select_path:
    # The fine motion luma, as the luma pass makes it: the mean luma of each divisor-by-divisor block.
    fw, fh = -(-W // div), -(-H // div)
    luma = lambda x: (x.astype(np.float32) @ np.array([0.299, 0.587, 0.114], np.float32))[:fh * div, :fw * div] \
        .reshape(fh, div, fw, div).mean(axis=(1, 3)).round().astype(np.uint8)
    tex(0, luma(A), gl.GL_R8, gl.GL_RED, gl.GL_UNSIGNED_BYTE, fw, fh, gl.GL_LINEAR)
    tex(1, luma(B), gl.GL_R8, gl.GL_RED, gl.GL_UNSIGNED_BYTE, fw, fh, gl.GL_LINEAR)
    dense = gl.glGenTextures(1); gl.glActiveTexture(gl.GL_TEXTURE5); gl.glBindTexture(gl.GL_TEXTURE_2D, dense)
    gl.glTexStorage2D(gl.GL_TEXTURE_2D, 1, gl.GL_RGBA16F, fw, fh)
    for p in (gl.GL_TEXTURE_MIN_FILTER, gl.GL_TEXTURE_MAG_FILTER): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, gl.GL_LINEAR)
    for p in (gl.GL_TEXTURE_WRAP_S, gl.GL_TEXTURE_WRAP_T): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, gl.GL_CLAMP_TO_EDGE)
    # The same values GpuMotionSearch.kt generates.
    defines = "\n".join(f"#define {k} {v}" for k, v in dict(
        BLOCK_SIZE=8, SELECT_WORKGROUP_SIDE=8, BINDING_PREV_LUMA=0, BINDING_NEXT_LUMA=1, BINDING_SELECT_FIELD=2,
        BINDING_MOTION_IMAGE=0, LOC_PLANE_SIZE=0, LOC_PHASE=2).items())
    src = open(select_path).read()
    src = src.split("\n", 1)[0] + "\n" + defines + "\n" + src.split("\n", 1)[1]
    cprog = gl.glCreateProgram(); gl.glAttachShader(cprog, compile_(gl.GL_COMPUTE_SHADER, src)); gl.glLinkProgram(cprog)
    if not gl.glGetProgramiv(cprog, gl.GL_LINK_STATUS): sys.exit(gl.glGetProgramInfoLog(cprog).decode())
    gl.glUseProgram(cprog)
    gl.glUniform2i(0, fw, fh)
    gl.glUniform1f(2, t)
    gl.glBindImageTexture(0, dense, 0, False, 0, gl.GL_WRITE_ONLY, gl.GL_RGBA16F)
    gl.glDispatchCompute(-(-fw // 8), -(-fh // 8), 1)
    gl.glMemoryBarrier(gl.GL_TEXTURE_FETCH_BARRIER_BIT)
    tex(0, rgba(A), gl.GL_RGBA8, gl.GL_RGBA, gl.GL_UNSIGNED_BYTE, W, H, gl.GL_LINEAR)
    tex(1, rgba(B), gl.GL_RGBA8, gl.GL_RGBA, gl.GL_UNSIGNED_BYTE, W, H, gl.GL_LINEAR)
    gl.glActiveTexture(gl.GL_TEXTURE2); gl.glBindTexture(gl.GL_TEXTURE_2D, dense)
    field_scale = (W / (div * fw), H / (div * fh))

target(gl.GL_RGBA8, W, H)
common(prog)
gl.glUniform2f(7, div / W, div / H)
gl.glUniform2f(8, *field_scale)
gl.glUniform1f(9, 1.0)
gl.glUniform1i(10, 0)
gl.glDrawArrays(gl.GL_TRIANGLE_STRIP, 0, 4)
buf = np.empty((H, W, 4), np.uint8)
gl.glReadPixels(0, 0, W, H, gl.GL_RGBA, gl.GL_UNSIGNED_BYTE, buf)
img = buf[..., :3]

err = np.abs(img.astype(int) - T.astype(int)).max(axis=2)
# Only where the two real frames differ: a caption that differs between the truth clip and the source is not motion.
moving = np.abs(A.astype(int) - B.astype(int)).max(axis=2) > 8
ys, xs = np.nonzero(moving)
y0, y1, x0, x1 = max(ys.min() - 16, 0), min(ys.max() + 16, H), max(xs.min() - 16, 0), min(xs.max() + 16, W)
region = err[y0:y1, x0:x1]
print(f"whole mean={err.mean():.3f}  region mean={region.mean():.2f} p99={np.percentile(region, 99):.0f} "
      f"pixels>32={int((region > 32).sum())}")
try:
    from PIL import Image
    crop = lambda x: Image.fromarray(np.ascontiguousarray(x[y0:y1, x0:x1])).resize(((x1 - x0) * 3, (y1 - y0) * 3), Image.NEAREST)
    crop(img).save(prefix + "_warp.png"); crop(T).save(prefix + "_truth.png")
except ImportError:
    pass
