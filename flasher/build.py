"""Build a self-contained Windows x64 flasher from the generic ESP-IDF builds."""
import argparse
import hashlib
from importlib import metadata
import json
from pathlib import Path
import platform
import subprocess
import sys
import tempfile

from PIL import Image

from payload import ASSETS, FILES, REVISIONS, ROOT, VERSION, build_path, load_images, validate_images

HERE = Path(__file__).resolve().parent
OUTPUT = ROOT / "dist"
WORK = ASSETS.parent


def prepare():
    for board in REVISIONS:
        source = build_path(board)
        cache = (source / "CMakeCache.txt").read_text(encoding="utf-8").splitlines()
        if ("P4_GENERIC_FIRMWARE:BOOL=ON" not in cache or "P4_BOARD:STRING=" + board not in cache):
            raise ValueError(f"{board} 需要独立的通用固件构建目录")
        info = json.loads((source / "flasher_args.json").read_text(encoding="utf-8"))
        flash_files = {int(addr, 0): name for addr, name in info["flash_files"].items()}
        if (flash_files != FILES or info["extra_esptool_args"]["chip"] != "esp32p4"
                or info["flash_settings"] != {"flash_mode": "dio", "flash_size": "16MB", "flash_freq": "80m"}):
            raise ValueError(f"{board} 烧录参数与当前工具不匹配")
        images = {addr: (source / name).read_bytes() for addr, name in FILES.items()}
        validate_images(board, images)
        folder = ASSETS / board
        folder.mkdir(parents=True, exist_ok=True)
        hashes = {}
        for addr, name in FILES.items():
            (folder / Path(name).name).write_bytes(images[addr])
            hashes[name] = hashlib.sha256(images[addr]).hexdigest()
        (folder / "sha256.json").write_text(json.dumps(hashes, indent=2), encoding="utf-8")
        load_images(board)
    with Image.open(ROOT / "android/app/src/main/res/drawable-xxxhdpi/wl_car.png") as icon:
        icon.save(ASSETS / "app.ico", sizes=[(n, n) for n in (16, 24, 32, 48, 64, 128, 256)])
        icon.thumbnail((180, 180), Image.Resampling.LANCZOS)
        icon.save(ASSETS / "car.png")
    notices = []
    for name in ("esptool", "esp-idf-nvs-partition-gen", "esp-pylib", "pyserial", "Pillow",
                 "cryptography", "click", "rich", "rich-click", "reedsolo", "PyYAML",
                 "websockets", "bitstring", "intelhex", "pyinstaller", "cffi", "pycparser",
                 "colorama", "markdown-it-py", "mdurl", "pygments"):
        try:
            pkg = metadata.distribution(name)
        except metadata.PackageNotFoundError:
            continue
        notices.append(f"{name} {pkg.version}")
        for file in pkg.files or ():
            if file.name.upper().startswith(("LICEN", "COPYING", "NOTICE")) and ".dist-info/" in str(file):
                notices.append(file.read_binary().decode("utf-8", errors="replace"))
    (ASSETS / "licenses.txt").write_text("\n\n".join(notices), encoding="utf-8")


def build():
    if sys.platform != "win32" or platform.machine().lower() != "amd64":
        raise SystemExit("请使用 64 位 Windows 和 x64 Python 打包。")
    name = f"微联小车烧录工具-v{VERSION}"
    # Never bundle an entire project directory, including previous builds or local settings.
    files = [ASSETS / n for n in ("app.ico", "car.png", "licenses.txt")]
    for board in REVISIONS:
        files += [ASSETS / board / Path(n).name for n in (*FILES.values(), "sha256.json")]
    data = []
    for src in files:
        data.extend(["--add-data", f"{src}:{src.parent.relative_to(WORK).as_posix()}"])
    subprocess.run([sys.executable, "-m", "PyInstaller", "--noconfirm", "--clean",
                    "--onefile", "--windowed", "--noupx", "--name", name,
                    "--icon", str(ASSETS / "app.ico"), "--workpath", str(WORK / "work"),
                    "--specpath", str(WORK), "--distpath", str(OUTPUT),
                    "--collect-data", "esptool", "--hidden-import", "serial.tools.list_ports_windows",
                    "--hidden-import", "serial.serialwin32", "--copy-metadata", "esptool",
                    "--copy-metadata", "esp-pylib", "--copy-metadata", "esp-idf-nvs-partition-gen",
                    *data, str(HERE / "app.py")], check=True)
    exe = OUTPUT / (name + ".exe")
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run([str(exe), "--self-test"], cwd=tmp, check=True, timeout=60)
    print(exe.name, hashlib.sha256(exe.read_bytes()).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--prepare-only", action="store_true")
    args = parser.parse_args()
    prepare()
    if not args.prepare_only:
        build()
