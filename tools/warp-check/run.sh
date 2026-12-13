#!/usr/bin/env bash
# Scores the warp on one frame pair against the true in-between, off the device (Mesa llvmpipe through EGL
# surfaceless). Takes a clip at some rate and the same scene at twice the rate, so frame 2k+1 of the second is the true
# midpoint of frames k and k+1 of the first (the saucer clips are made that way). Prints the error with the block field
# alone and with the per-pixel vector selection, and saves crops of the moving area.
# Needs ffmpeg, java, a standalone kotlinc, python3 with numpy, PyOpenGL and Pillow, and Mesa's EGL and GLES.
# Usage: tools/warp-check/run.sh clip.mp4 clip_double_rate.mp4 frame divisor [work dir]
set -euo pipefail
repo="$(cd "$(dirname "$0")/../.." && pwd)"
clip="$(realpath "$1")"; truth="$(realpath "$2")"; frame="$3"; divisor="$4"
work="${5:-$(mktemp -d)}"
mkdir -p "$work"
cd "$work"
size=$(ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=p=0:s=x "$clip")
width=${size%x*}; height=${size#*x}

grab() { ffmpeg -loglevel error -y -i "$1" -vf "select=eq(n\,$2)" -vframes 1 -f rawvideo -pix_fmt rgb24 "$3"; }
grab "$clip" "$frame" a.rgb
grab "$clip" $((frame + 1)) b.rgb
grab "$truth" $((2 * frame + 1)) truth.rgb

kotlinc "$repo/engine/impl/src/main/kotlin/com/example/smoothplayer/engine/impl/interp/MotionSearch.kt" \
  "$repo/tools/pan-check/PanCheck.kt" "$repo/tools/warp-check/FieldDump.kt" -include-runtime -d fielddump.jar 2>/dev/null
read -r columns rows < <(java -cp fielddump.jar com.example.smoothplayer.engine.impl.interp.FieldDumpKt \
  a.rgb b.rgb "$width" "$height" "$divisor" field.f32 2>/dev/null | tail -1)

shaders="$repo/engine/impl/src/main/assets/shaders"
args=("$shaders/warp.frag" a.rgb b.rgb truth.rgb field.f32 "$columns" "$rows" "$width" "$height" "$divisor" 0.5)
echo -n "block field:     "; python3 -I "$repo/tools/warp-check/warp_render.py" "${args[@]}" block
echo -n "per-pixel field: "; SELECT="$shaders/vector_select.comp" python3 -I "$repo/tools/warp-check/warp_render.py" \
  "${args[@]}" select
echo "Crops are in $work"
