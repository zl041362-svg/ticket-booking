# -*- coding: utf-8 -*-
"""M5.5 核销台验收夹具：把二维码 PNG 排成画面并转成 Chromium 可读的 Y4M。

只生成测试媒体，不接触业务数据。Y4M 使用 480x360、10fps、I420 有限范围。
"""

import json
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw


def compose(plan, out_dir):
    out_dir = Path(out_dir)
    images_dir = out_dir / "png"
    images_dir.mkdir(parents=True, exist_ok=True)
    made = {}
    for entry in plan["images"]:
        width = int(entry.get("width", 480))
        height = int(entry.get("height", 360))
        canvas = Image.new("RGB", (width, height), entry.get("background", "#ffffff"))
        draw = ImageDraw.Draw(canvas)
        for slot in entry.get("slots", []):
            source = Image.open(slot["src"]).convert("RGB")
            x, y, w, h = [int(v) for v in slot["box"]]
            source = source.resize((w, h), Image.Resampling.NEAREST)
            canvas.paste(source, (x, y))
        if entry.get("caption"):
            draw.text((12, height - 24), entry["caption"], fill="#666666")
        target = images_dir / f"{entry['name']}.png"
        canvas.save(target, format="PNG", optimize=False)
        made[entry["name"]] = {"file": str(target), "width": width, "height": height, "mode": "RGB", "format": "PNG"}
    return made


def i420_bytes(image):
    rgb = np.asarray(image.convert("RGB"), dtype=np.float32)
    r, g, b = rgb[..., 0], rgb[..., 1], rgb[..., 2]
    y = 16.0 + (65.481 * r + 128.553 * g + 24.966 * b) / 255.0
    u = 128.0 + (-37.797 * r - 74.203 * g + 112.0 * b) / 255.0
    v = 128.0 + (112.0 * r - 93.786 * g - 18.214 * b) / 255.0
    y = np.clip(np.rint(y), 16, 235).astype(np.uint8)
    h, w = y.shape
    if h % 2 or w % 2:
        raise ValueError(f"Y4M I420 需要偶数尺寸，得到 {w}x{h}")
    u = np.clip(np.rint(u), 16, 240)
    v = np.clip(np.rint(v), 16, 240)
    u = u.reshape(h // 2, 2, w // 2, 2).mean(axis=(1, 3))
    v = v.reshape(h // 2, 2, w // 2, 2).mean(axis=(1, 3))
    return y.tobytes() + np.rint(u).astype(np.uint8).tobytes() + np.rint(v).astype(np.uint8).tobytes()


def write_y4m(frames, fps, target):
    width, height = frames[0].size
    if any(frame.size != (width, height) for frame in frames):
        raise ValueError("同一 Y4M 的帧尺寸必须一致")
    header = f"YUV4MPEG2 W{width} H{height} F{fps}:1 Ip A1:1 C420jpeg\n".encode("ascii")
    with open(target, "wb") as handle:
        handle.write(header)
        for frame in frames:
            handle.write(b"FRAME\n")
            handle.write(i420_bytes(frame))
    return {
        "file": str(target),
        "width": width,
        "height": height,
        "fps": fps,
        "frameCount": len(frames),
        "durationSeconds": len(frames) / fps if fps else None,
        "codec": "Y4M I420 limited range (C420jpeg)",
    }


def main():
    plan_file, out_dir = sys.argv[1], sys.argv[2]
    plan = json.loads(Path(plan_file).read_text(encoding="utf-8"))
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    images = compose(plan, out_dir)
    videos = {}
    for spec in plan.get("videos", []):
        sequence = spec.get("sequence")
        if sequence:
            frames = []
            for step in sequence:
                frame = Image.open(images[step["image"]]["file"]).convert("RGB")
                frames.extend([frame.copy() for _ in range(int(step["frames"]))])
        else:
            frame = Image.open(images[spec["image"]]["file"]).convert("RGB")
            frames = [frame.copy() for _ in range(int(spec["frames"]))]
        info = write_y4m(frames, int(spec.get("fps", 10)), out_dir / f"{spec['name']}.y4m")
        info["name"] = spec["name"]
        info["sequence"] = sequence or [{"image": spec["image"], "frames": int(spec["frames"])}]
        info["simulatedCamera"] = True
        videos[spec["name"]] = info
    print(json.dumps({"images": images, "videos": videos}, ensure_ascii=True))


if __name__ == "__main__":
    main()
