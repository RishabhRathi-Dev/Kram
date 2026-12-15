"""Encode the console's recorded viewport frames as GIF and optional MP4."""
import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess

from PIL import Image


def encode_mp4(frame_dir, recording, ffmpeg):
    if not ffmpeg:
        ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        try:
            import imageio_ffmpeg
        except ImportError as error:
            raise RuntimeError("MP4 requires FFmpeg or imageio-ffmpeg==0.6.0; alternatively pass --ffmpeg PATH") from error
        ffmpeg = imageio_ffmpeg.get_ffmpeg_exe()
    manifest = ["ffconcat version 1.0"]
    entries = recording["frames"]
    for index, entry in enumerate(entries):
        if not re.fullmatch(r"frame-\d+\.png", entry["file"]):
            raise ValueError("MP4 input must use the capture script's frame filenames")
        end = entries[index + 1]["at"] if index + 1 < len(entries) else recording["end"]
        duration = end - entry["at"]
        if duration <= 0:
            raise ValueError("Recorded frame timestamps must increase")
        manifest.extend([f"file '{entry['file']}'", "option framerate 1000", f"duration {duration / 1000:.3f}"])
    # The concat demuxer needs a final image to preserve the last frame's hold.
    manifest.extend([f"file '{entries[-1]['file']}'", "option framerate 1000"])
    concat_file = frame_dir / "frames.ffconcat"
    concat_file.write_text("\n".join(manifest) + "\n", encoding="utf-8")
    encoded = frame_dir / "publish-run-inspect.mp4"
    subprocess.run([
        str(ffmpeg), "-hide_banner", "-loglevel", "error", "-y",
        "-f", "concat", "-safe", "0", "-i", str(concat_file),
        "-an", "-c:v", "libx264", "-preset", "slow", "-tune", "stillimage",
        "-crf", "20", "-bf", "0", "-pix_fmt", "yuv420p", "-fps_mode", "vfr",
        "-enc_time_base", "1/1000", "-video_track_timescale", "1000",
        "-movflags", "+faststart", str(encoded),
    ], check=True)
    # Decode every encoded frame before publishing the refreshed asset set.
    subprocess.run([str(ffmpeg), "-hide_banner", "-loglevel", "error", "-i", str(encoded),
                    "-f", "null", "-"], check=True)
    return encoded


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("frames", type=Path, help="Frame directory printed by capture-media.cjs")
    parser.add_argument("--output", type=Path, default=Path("docs/media/publish-run-inspect.gif"))
    parser.add_argument("--mp4", action="store_true", help="Also encode a silent H.264 MP4 beside the GIF")
    parser.add_argument("--ffmpeg", type=Path, help="FFmpeg executable (otherwise use PATH or imageio-ffmpeg)")
    args = parser.parse_args()
    recording = json.loads((args.frames / "frames.json").read_text())
    assets = args.frames / "assets"
    names = ["workflow-designer.png", "completed-run.png", "parallel-loop.png", "capture.json"]
    for name in names:
        if not (assets / name).is_file():
            raise ValueError("Capture is incomplete; run capture-media.cjs successfully first")
    frames = []
    durations = []
    for index, entry in enumerate(recording["frames"]):
        with Image.open(args.frames / entry["file"]) as source:
            # Keep the original viewport and text; quantize only for GIF encoding.
            frames.append(source.convert("RGB").quantize(colors=128))
        end = recording["frames"][index + 1]["at"] if index + 1 < len(recording["frames"]) else recording["end"]
        durations.append(max(20, round((end - entry["at"]) / 10) * 10))
    if not frames:
        raise ValueError("No recorded frames found")
    encoded = args.frames / "publish-run-inspect.gif"
    frames[0].save(encoded, save_all=True, append_images=frames[1:], duration=durations,
                   loop=0, optimize=True, disposal=1)
    with Image.open(encoded) as result:
        result.seek(result.n_frames - 1)
        result.load()
    mp4 = encode_mp4(args.frames, recording, args.ffmpeg) if args.mp4 else None
    # Publish only after capture and encoding both succeed.
    args.output.parent.mkdir(parents=True, exist_ok=True)
    for name in names:
        shutil.copyfile(assets / name, args.output.parent / name)
    shutil.copyfile(encoded, args.output)
    if mp4:
        mp4_output = args.output.with_suffix(".mp4")
        shutil.copyfile(mp4, mp4_output)
        print(f"{mp4_output}: H.264, silent, {mp4_output.stat().st_size / 1024:.0f} KiB")
    with Image.open(args.output) as result:
        print(f"{args.output}: {result.n_frames} frames, {sum(durations) / 1000:.1f}s, "
              f"{args.output.stat().st_size / 1024:.0f} KiB")


if __name__ == "__main__":
    main()
