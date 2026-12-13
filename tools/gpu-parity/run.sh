#!/usr/bin/env bash
# Checks off the device that the GPU motion search gives the CPU reference's field (GpuMotionSearchTest does the same
# on the phone). Takes frame n and n+1 of a clip. Needs ffmpeg, java, a standalone kotlinc, python3 with numpy and
# PyOpenGL, and Mesa's EGL and GLES. Usage: tools/gpu-parity/run.sh clip.mp4 frame divisor [work dir]
set -euo pipefail
repo="$(cd "$(dirname "$0")/../.." && pwd)"
clip="$(realpath "$1")"; frame="$2"; divisor="$3"
work="${4:-$(mktemp -d)}"
mkdir -p "$work"
cd "$work"
size=$(ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=p=0:s=x "$clip")
grab() { ffmpeg -loglevel error -y -i "$clip" -vf "select=eq(n\,$1)" -vframes 1 -f rawvideo -pix_fmt rgb24 "$2"; }
grab "$frame" a.rgb
grab $((frame + 1)) b.rgb
interp="$repo/engine/impl/src/main/kotlin/com/example/smoothplayer/engine/impl/interp"
kotlinc "$interp/MotionSearch.kt" "$repo/tools/pan-check/PanCheck.kt" "$repo/tools/gpu-parity/ParityDump.kt" \
  -include-runtime -d parity.jar 2>/dev/null
java -cp parity.jar com.example.smoothplayer.engine.impl.interp.ParityDumpKt a.rgb b.rgb "${size%x*}" "${size#*x}" \
  "$divisor" . 2>/dev/null
python3 -I "$repo/tools/gpu-parity/gpu_parity.py" "$repo/engine/impl/src/main/assets/shaders" "$interp" .
