"""Build the English .wp2app with the pinned FMC SDK."""

import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory


REPO = Path(__file__).resolve().parents[1]
SDK_URL = "https://github.com/fmctools/cmf-watch-sdk"
SDK_REV = "cccaf794a372f98ec223ffa6f25db0960cb1c1c6"
SDK = REPO / ".build" / "cmf-watch-sdk"
TARGET = "thumbv7em-none-eabi"
APP = "ai-chat"
VERSION = "7"


def run(*arguments, **kwargs):
    subprocess.run(arguments, check=True, **kwargs)


def main():
    SDK.parent.mkdir(exist_ok=True)
    if not SDK.exists():
        run("git", "clone", "--no-checkout", SDK_URL, SDK)
    run("git", "-C", SDK, "checkout", "--detach", SDK_REV)

    source = REPO / "watch" / APP
    shutil.copytree(source, SDK / "sdk" / "examples" / APP, dirs_exist_ok=True)
    manifest = SDK / "sdk" / "Cargo.toml"
    workspace = manifest.read_text(encoding="utf-8")
    member = f'"examples/{APP}"'
    if member not in workspace:
        manifest.write_text(
            workspace.replace("members = [", f"members = [{member}, ", 1),
            encoding="utf-8",
        )

    icon = SDK.parent / f"{APP}.wp2icon"
    uv = ("uv", "run", "--locked", "--python", "3.12", "--project", SDK)
    run(*uv, "python", "-m", "wp2apps.icon", source / "icon.png", icon)
    run("cargo", "build", "--release", "-p", APP, "--target", TARGET,
        cwd=SDK / "sdk", env={**os.environ, "WP2_ICON": str(icon)})

    elf = SDK / "sdk" / "target" / TARGET / "release" / APP
    image = SDK.parent / f"{APP}.bin"
    run("rust-objcopy", "-O", "binary", "--set-section-flags", ".data=alloc,load,contents", elf, image)

    dist = REPO / "dist"
    dist.mkdir(exist_ok=True)
    package = dist / f"cmf-ai-chat-v{VERSION}-en.wp2app"
    with TemporaryDirectory(dir=dist) as temp:
        candidate = Path(temp) / package.name
        run(*uv, "wp2apps", "pack", image, "--elf", elf, "--name", APP,
            "--version", VERSION, "--output", candidate)
        run(*uv, "wp2apps", "info", candidate)
        candidate.replace(package)


if __name__ == "__main__":
    main()
