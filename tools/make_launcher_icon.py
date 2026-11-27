"""
从 logo-so-mask.png（So 字标的 alpha 遮罩）生成 Android 自适应图标前景。

## 为什么用位图而不是 vector

那个 So 是连笔字标，有笔锋和粗细变化 —— 手写成 path 会变形
（设计稿里也记着这条：手写贝塞尔画了三版都变形，最后改用 alpha 遮罩）。

## Adaptive icon 的尺寸约定

- 画布 108×108 dp，但系统可能裁成任意形状
- **安全区是中间 66×66 dp**（直径 72dp 的圆内），超出可能被裁掉
- 所以要留足边距，图形只占中间那一块

输出给 mipmap-*dpi 的各档位前景图。
"""

import os
from PIL import Image

BASE = r"E:\DSH_zone\quarkcinema"
SRC = os.path.join(BASE, "design", "ui-templates", "assets", "logo-so-mask.png")
RES = os.path.join(BASE, "app", "app", "src", "main", "res")

# 图标字标颜色：亮蓝（清新调，不是界面里的 #4C5EE8）
#
# 界面用的 #4C5EE8 偏深偏紫，那是给正文按钮用的 ——
# 放到白底图标上会显得闷。图标要「一眼清新」，取更亮更浅的蓝。
# 和桌面其它播放器（mpvKt 的紫、MX 的亮蓝）并排不显得沉。
ACCENT = (64, 132, 255, 255)  # #4084FF

# adaptive icon 画布 108dp，前景图各 dpi 的像素边长
# （108dp：mdpi=108, hdpi=162, xhdpi=216, xxhdpi=324, xxxhdpi=432）
DPIS = {
    "mipmap-mdpi": 108,
    "mipmap-hdpi": 162,
    "mipmap-xhdpi": 216,
    "mipmap-xxhdpi": 324,
    "mipmap-xxxhdpi": 432,
}

# 图形占画布的比例。
#
# Android 自适应图标的安全区是中间 66/108 ≈ 0.61 —— 那是**能放进内容**的
# 上限，不是「应该撑满」。真机上看 0.62 太顶了：字标贴着圆角遮罩，
# 四周没白，显得闷。
#
# 收到 0.52：四周留出明显白边，字标缩进安全区内部。
# 桌面图标在小尺寸下（文件夹缩略、通知栏、最近任务）靠留白才认得出形状。
WIDTH_RATIO = 0.52


def build(canvas_px: int) -> Image.Image:
    mask = Image.open(SRC).convert("RGBA")
    mw, mh = mask.size

    target_w = int(canvas_px * WIDTH_RATIO)
    target_h = int(target_w * mh / mw)

    # 用 alpha 当遮罩，染成主题色 —— 和网页里 mask-image + background 同原理
    alpha = mask.split()[3].resize((target_w, target_h), Image.LANCZOS)
    glyph = Image.new("RGBA", (target_w, target_h), ACCENT)
    glyph.putalpha(alpha)

    canvas = Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
    canvas.paste(
        glyph,
        ((canvas_px - target_w) // 2, (canvas_px - target_h) // 2),
        glyph,
    )
    return canvas


def main():
    src_size = Image.open(SRC).size
    print(f"源遮罩: {src_size[0]}x{src_size[1]}")

    for folder, px in DPIS.items():
        out_dir = os.path.join(RES, folder)
        os.makedirs(out_dir, exist_ok=True)
        img = build(px)
        out = os.path.join(out_dir, "ic_launcher_foreground.png")
        img.save(out, "PNG", optimize=True)

        # 顺带覆盖旧的 foreground.xml（它先被找到就会用 XML，导致位图不生效）
        xml = os.path.join(out_dir, "ic_launcher_foreground.xml")
        if os.path.exists(xml):
            os.remove(xml)
            print(f"  删掉旧的 {folder}/ic_launcher_foreground.xml")

        size_kb = os.path.getsize(out) / 1024
        print(f"  {folder}: {px}x{px}  ({size_kb:.1f} KB)")

    # 旧的 vector 版前景在 mipmap/ 下，也要删 —— 否则 drawable 解析会撞
    legacy = os.path.join(RES, "mipmap", "ic_launcher_foreground.xml")
    if os.path.exists(legacy):
        os.remove(legacy)
        print("  删掉旧的 mipmap/ic_launcher_foreground.xml（播放三角）")

    print("\n完成。背景色沿用 values/colors.xml 的 #0B0E14（深色）。")


if __name__ == "__main__":
    main()
