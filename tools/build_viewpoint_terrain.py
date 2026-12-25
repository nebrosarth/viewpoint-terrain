"""Rebuild the small KnoxMap-owned Java companion against ZombieBuddy.

    python tools/build_viewpoint_terrain.py <path-to-ZombieBuddy.jar>

No third-party classes are included in the output JAR.
"""
from __future__ import annotations

import argparse
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "java" / "knoxmap" / "terrain"
OUTPUT = ROOT / "data" / "KnoxMapViewpointTerrain.jar"


def build(zombie_buddy: Path):
    if not zombie_buddy.is_file():
        raise FileNotFoundError(zombie_buddy)
    with TemporaryDirectory(prefix="knoxmap-terrain-") as temp:
        classes = Path(temp)
        subprocess.run(["javac", "--release", "17", "-cp", str(zombie_buddy), "-d", str(classes),
                        *(str(path) for path in sorted(SOURCE.glob("*.java")))], check=True)
        staged = OUTPUT.with_suffix(".part")
        with ZipFile(staged, "w", compression=ZIP_DEFLATED) as jar:
            manifest = ZipInfo("META-INF/MANIFEST.MF", date_time=(2026, 1, 1, 0, 0, 0))
            jar.writestr(manifest, b"Manifest-Version: 1.0\r\n\r\n")
            for path in sorted(classes.rglob("*.class")):
                entry = ZipInfo(path.relative_to(classes).as_posix(), date_time=(2026, 1, 1, 0, 0, 0))
                entry.compress_type = ZIP_DEFLATED
                jar.writestr(entry, path.read_bytes())
        staged.replace(OUTPUT)
    print(OUTPUT)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("zombie_buddy", type=Path)
    build(parser.parse_args().zombie_buddy)