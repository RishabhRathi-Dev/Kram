"""Encode the console's recorded viewport frames as a compact, looping GIF."""
import argparse
import json
from pathlib import Path
import shutil

from PIL import Image


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("frames", type=Path, help="Frame directory printed by capture-media.cjs")
    parser.add_argument("--output", type=Path, default=Path("docs/media/publish-run-inspect.gif"))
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
    # Publish only after capture and encoding both succeed.
    args.output.parent.mkdir(parents=True, exist_ok=True)
    for name in names:
        shutil.copyfile(assets / name, args.output.parent / name)
    shutil.copyfile(encoded, args.output)
    with Image.open(args.output) as result:
        print(f"{args.output}: {result.n_frames} frames, {sum(durations) / 1000:.1f}s, "
              f"{args.output.stat().st_size / 1024:.0f} KiB")


if __name__ == "__main__":
    main()
