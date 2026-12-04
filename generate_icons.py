import os
from PIL import Image, ImageDraw

def generate_icons(logo_path, res_dir):
    # Base configuration
    # Adaptive: 108dp base (standardized as 432px for high-res source)
    # Legacy sizes in pixels
    sizes = {
        'mdpi': 48,
        'hdpi': 72,
        'xhdpi': 96,
        'xxhdpi': 144,
        'xxxhdpi': 192
    }

    img = Image.open(logo_path).convert("RGBA")

    # Generate Adaptive Icon Foreground (ic_launcher_foreground)
    # The logo should be scaled to fit within the 66dp safe zone of a 108dp canvas.
    # 108dp canvas -> safe zone is 66dp. 66/108 = 0.61 approx.
    # Let's use 432x432 for the foreground source.
    fg_canvas_size = 432
    fg_safe_size = int(fg_canvas_size * 0.61)

    # Scale logo to safe size
    logo_w, logo_h = img.size
    scale = min(fg_safe_size / logo_w, fg_safe_size / logo_h)
    new_logo_size = (int(logo_w * scale), int(logo_h * scale))
    scaled_logo = img.resize(new_logo_size, Image.LANCZOS)

    # Center on canvas
    fg_img = Image.new("RGBA", (fg_canvas_size, fg_canvas_size), (0, 0, 0, 0))
    fg_img.paste(scaled_logo, ((fg_canvas_size - new_logo_size[0]) // 2, (fg_canvas_size - new_logo_size[1]) // 2), scaled_logo)

    fg_dir = os.path.join(res_dir, 'drawable-nodpi')
    os.makedirs(fg_dir, exist_ok=True)
    fg_img.save(os.path.join(fg_dir, 'ic_launcher_foreground.png'))

    # Generate Monochrome layer (themed icons) - basically grayscale/alpha
    mono_img = fg_img.copy()
    alpha = mono_img.split()[3]
    mono_img = mono_img.convert("L").convert("RGBA")
    mono_img.putalpha(alpha)
    mono_img.save(os.path.join(fg_dir, 'ic_launcher_monochrome.png'))

    # Generate Legacy Icons
    for density, size in sizes.items():
        den_dir = os.path.join(res_dir, f'mipmap-{density}')
        os.makedirs(den_dir, exist_ok=True)

        # ic_launcher (square with background)
        # Use #0F1B33 as requested
        bg_color = (15, 27, 51, 255)
        legacy_sq = Image.new("RGBA", (size, size), bg_color)

        # Scale logo to about 80% of legacy icon size
        l_scale = (size * 0.8) / max(logo_w, logo_h)
        l_size = (int(logo_w * l_scale), int(logo_h * l_scale))
        l_logo = img.resize(l_size, Image.LANCZOS)

        legacy_sq.paste(l_logo, ((size - l_size[0]) // 2, (size - l_size[1]) // 2), l_logo)
        legacy_sq.save(os.path.join(den_dir, 'ic_launcher.png'))

        # ic_launcher_round (circle with background)
        legacy_rd = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        draw = ImageDraw.Draw(legacy_rd)
        draw.ellipse((0, 0, size-1, size-1), fill=bg_color)
        legacy_rd.paste(l_logo, ((size - l_size[0]) // 2, (size - l_size[1]) // 2), l_logo)
        legacy_rd.save(os.path.join(den_dir, 'ic_launcher_round.png'))

generate_icons('/home/dev/projects/native-android-app/app/src/main/res/drawable/logo.png', '/home/dev/projects/native-android-app/app/src/main/res')
