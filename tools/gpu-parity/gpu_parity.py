"""Runs motion_coarse, motion_search and motion_median on Mesa llvmpipe (GLES 3.1, EGL surfaceless) over the planes
ParityDump wrote, and compares the field with the CPU reference. The config is read from MotionSearch.kt. Exits 1 on
any integer mismatch. Usage: gpu_parity.py shader_dir interp_kotlin_dir work_dir"""
import ctypes, os, sys, re
os.environ.setdefault("PYOPENGL_PLATFORM", "egl"); os.environ.setdefault("EGL_PLATFORM", "surfaceless")
import numpy as np
from OpenGL import EGL, GLES3 as gl
shaders, kt, work = sys.argv[1:4]
dpy = EGL.eglGetDisplay(EGL.EGL_DEFAULT_DISPLAY); EGL.eglInitialize(dpy, None, None)
cfg = EGL.EGLConfig(); n = EGL.EGLint()
EGL.eglChooseConfig(dpy, (EGL.EGLint * 7)(EGL.EGL_SURFACE_TYPE, EGL.EGL_PBUFFER_BIT, EGL.EGL_RENDERABLE_TYPE, 0x40, EGL.EGL_NONE, 0, 0), ctypes.byref(cfg), 1, ctypes.byref(n))
EGL.eglBindAPI(EGL.EGL_OPENGL_ES_API)
ctx = EGL.eglCreateContext(dpy, cfg, EGL.EGL_NO_CONTEXT, (EGL.EGLint * 5)(0x3098, 3, 0x30FB, 1, EGL.EGL_NONE))
EGL.eglMakeCurrent(dpy, EGL.EGL_NO_SURFACE, EGL.EGL_NO_SURFACE, ctx)
# Config values parsed from the Kotlin sources, so the check follows the code.
ms = open(os.path.join(kt, "MotionSearch.kt")).read()
def val(name):
    return int(re.search(r"val %s: Int = (\d+)" % name, ms).group(1))
B, CR, RR, CW, SW = val("blockSize"), val("coarseRange"), val("refineRange"), val("coarseWeight"), val("smoothnessWeight")
CENTRES = int(re.search(r"const val REFINE_CENTRES = (\d+)", ms).group(1)) if "REFINE_CENTRES" in ms else 1
cand = max((2*CR+1)**2, CENTRES*(2*RR+1)**2); bits = (cand-1).bit_length()
defs = f"""#define BLOCK_SIZE {B}
#define COARSE_RANGE {CR}
#define REFINE_RANGE {RR}
#define REFINE_CENTRES {CENTRES}
#define COARSE_WEIGHT {CW}
#define SMOOTHNESS_WEIGHT {SW}
#define CANDIDATE_BITS {bits}
#define SEARCH_WORKGROUP_SIZE 64
#define MEDIAN_WORKGROUP_SIDE 8
#define BINDING_PREV_LUMA 0
#define BINDING_NEXT_LUMA 1
#define BINDING_RAW_FIELD 0
#define BINDING_FILTERED_FIELD 1
#define BINDING_COARSE_FIELD 2
#define BINDING_MOTION_IMAGE 0
#define LOC_PLANE_SIZE 0
#define LOC_GRID 1
"""
def prog(name):
    src = open(os.path.join(shaders, name)).read()
    src = src.split("\n", 1)[0] + "\n" + defs + src.split("\n", 1)[1]
    s = gl.glCreateShader(gl.GL_COMPUTE_SHADER); gl.glShaderSource(s, src); gl.glCompileShader(s)
    if not gl.glGetShaderiv(s, gl.GL_COMPILE_STATUS): sys.exit(name + ": " + gl.glGetShaderInfoLog(s).decode())
    p = gl.glCreateProgram(); gl.glAttachShader(p, s); gl.glLinkProgram(p)
    if not gl.glGetProgramiv(p, gl.GL_LINK_STATUS): sys.exit(gl.glGetProgramInfoLog(p).decode())
    return p
lines = open(os.path.join(work, "cpu.txt")).read().split("\n")
W, H, C, R = map(int, lines[0].split())
cpu = np.array([list(map(float, l.split())) for l in lines[1:] if l])
def tex(name, w, h):
    t = gl.glGenTextures(1); gl.glBindTexture(gl.GL_TEXTURE_2D, t)
    gl.glPixelStorei(gl.GL_UNPACK_ALIGNMENT, 1)
    gl.glTexStorage2D(gl.GL_TEXTURE_2D, 1, gl.GL_R8, w, h)
    gl.glTexSubImage2D(gl.GL_TEXTURE_2D, 0, 0, 0, w, h, gl.GL_RED, gl.GL_UNSIGNED_BYTE, np.fromfile(os.path.join(work, name), np.uint8))
    for p in (gl.GL_TEXTURE_MIN_FILTER, gl.GL_TEXTURE_MAG_FILTER): gl.glTexParameteri(gl.GL_TEXTURE_2D, p, gl.GL_NEAREST)
    return t
cw, ch = (W+1)//2, (H+1)//2
ta, tb, tac, tbc = tex("a.y", W, H), tex("b.y", W, H), tex("ac.y", cw, ch), tex("bc.y", cw, ch)
bufs = gl.glGenBuffers(3)
for b, size in zip(bufs, (C*R*8, C*R*24, C*R*24)):
    gl.glBindBuffer(gl.GL_SHADER_STORAGE_BUFFER, b); gl.glBufferData(gl.GL_SHADER_STORAGE_BUFFER, size, None, gl.GL_DYNAMIC_COPY)
img = gl.glGenTextures(1); gl.glBindTexture(gl.GL_TEXTURE_2D, img); gl.glTexStorage2D(gl.GL_TEXTURE_2D, 1, gl.GL_RGBA16F, C, R)
def bind(a, b):
    gl.glActiveTexture(gl.GL_TEXTURE0); gl.glBindTexture(gl.GL_TEXTURE_2D, a)
    gl.glActiveTexture(gl.GL_TEXTURE1); gl.glBindTexture(gl.GL_TEXTURE_2D, b)
p = prog("motion_coarse.comp"); gl.glUseProgram(p); bind(tac, tbc)
gl.glBindBufferBase(gl.GL_SHADER_STORAGE_BUFFER, 2, bufs[0]); gl.glUniform2i(0, cw, ch); gl.glUniform2i(1, C, R)
gl.glDispatchCompute(C, R, 1); gl.glMemoryBarrier(gl.GL_SHADER_STORAGE_BARRIER_BIT)
p = prog("motion_search.comp"); gl.glUseProgram(p); bind(ta, tb)
gl.glBindBufferBase(gl.GL_SHADER_STORAGE_BUFFER, 0, bufs[1]); gl.glUniform2i(0, W, H); gl.glUniform2i(1, C, R)
gl.glDispatchCompute(C, R, 1); gl.glMemoryBarrier(gl.GL_SHADER_STORAGE_BARRIER_BIT)
p = prog("motion_median.comp"); gl.glUseProgram(p)
gl.glBindBufferBase(gl.GL_SHADER_STORAGE_BUFFER, 1, bufs[2])
gl.glBindImageTexture(0, img, 0, False, 0, gl.GL_WRITE_ONLY, gl.GL_RGBA16F); gl.glUniform2i(1, C, R)
gl.glDispatchCompute((C+7)//8, (R+7)//8, 1); gl.glMemoryBarrier(gl.GL_ALL_BARRIER_BITS); gl.glFinish()
gl.glBindBuffer(gl.GL_SHADER_STORAGE_BUFFER, bufs[2])
ptr = gl.glMapBufferRange(gl.GL_SHADER_STORAGE_BUFFER, 0, C*R*24, gl.GL_MAP_READ_BIT)
raw = (ctypes.c_char * (C*R*24)).from_address(ptr).raw
gl.glUnmapBuffer(gl.GL_SHADER_STORAGE_BUFFER)
ints = np.frombuffer(raw, np.int32).reshape(-1, 6); fl = np.frombuffer(raw, np.float32).reshape(-1, 6)
dx_bad = np.sum(ints[:, 0] != cpu[:, 0].astype(int)) + np.sum(ints[:, 1] != cpu[:, 1].astype(int))
sub_err = max(np.abs(fl[:, 2] - cpu[:, 2]).max(), np.abs(fl[:, 3] - cpu[:, 3]).max())
res_err = np.abs(fl[:, 4] - cpu[:, 4]).max()
print(f"config coarse±{CR} refine±{RR} centres {CENTRES}: blocks {C*R}, integer mismatches {dx_bad}, max subpixel diff {sub_err:.2e}, max residual diff {res_err:.2e}, max |v| {np.abs(ints[:, :2]).max()}")
sys.exit(1 if dx_bad or sub_err > 1e-4 or res_err > 1e-3 else 0)
