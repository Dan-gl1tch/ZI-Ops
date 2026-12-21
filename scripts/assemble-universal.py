#!/usr/bin/env python3
"""Bundle same-version portable Windows and native Linux builds without repacking the tarball."""
import argparse
from pathlib import Path
import re
import tarfile
import zipfile

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("version")
p.add_argument("windows", type=Path)
p.add_argument("linux", type=Path)
p.add_argument("output", type=Path)
a = p.parse_args()
if not re.fullmatch(r"\d+(?:\.\d+){3}", a.version):
    p.error("Expected a four-component version")
if a.windows.name != "ZI-Ops.exe" or a.windows.parent.name != a.version:
    p.error("Use ZI-Ops.exe from the matching versioned Windows dist folder")
if a.linux.name != f"ZI-Ops-{a.version}-linux-x86_64.tar.gz":
    p.error("Linux archive filename does not match the requested version")
with a.windows.open("rb") as win:
    if win.read(2) != b"MZ":
        p.error("Not a Windows executable")
with tarfile.open(a.linux, "r:gz") as native:
    launcher = native.getmember("ZI-Ops/bin/ZI-Ops")
    if not launcher.isfile() or not launcher.mode & 0o111:
        p.error("Linux archive has no executable launcher")
with zipfile.ZipFile(a.output, "x", compression=zipfile.ZIP_STORED) as out:
    out.write(a.windows, "Windows/ZI-Ops.exe")
    out.write(a.linux, f"Linux/{a.linux.name}")
    out.writestr("README.txt", "Windows: extract Windows/ZI-Ops.exe and run it.\n"
                 "Linux: unpack the .tar.gz and run ZI-Ops/bin/ZI-Ops.\n"
                 "On either platform add --ui-self-test --software-render for the offline UI check.\n")
print(a.output)
