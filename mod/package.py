"""Packages World Autofish: the mod jar and a source zip.

Usage: python3 -I package.py <version> <classes dir>
Writes /home/user/world-autofish-fabric-26.2-<version>.jar and
/home/user/world-autofish-<version>-source.zip, the whole project as committed (never overwrites).
"""
import json
import os
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
version, classes = sys.argv[1], sys.argv[2]
src = os.path.join(ROOT, 'src')

mod = json.load(open(os.path.join(src, 'fabric.mod.json')))
if mod['version'] != version:
    raise SystemExit(f"fabric.mod.json says {mod['version']}, not {version}")

jar = f'/home/user/world-autofish-fabric-26.2-{version}.jar'
with zipfile.ZipFile(jar, 'x', zipfile.ZIP_DEFLATED) as out:
    out.write(os.path.join(src, 'META-INF/MANIFEST.MF'), 'META-INF/MANIFEST.MF')
    for name in ('fabric.mod.json', 'world_autofish.mixins.json', 'assets/world_autofish/lang/en_us.json', 'assets/world_autofish/panel.html'):
        out.write(os.path.join(src, name), name)
    count = 0
    for folder, _, files in sorted(os.walk(classes)):
        for f in sorted(files):
            if f.endswith('.class'):
                path = os.path.join(folder, f)
                out.write(path, os.path.relpath(path, classes))
                count += 1
print(jar, count, 'classes')

source = f'/home/user/world-autofish-{version}-source.zip'
prefix = f'world-autofish-{version}/'
# The whole project as committed: mod, backend, website, docs. git decides what belongs (no
# node_modules, no build output, no .env).
repo = os.path.dirname(ROOT)
tracked = subprocess.run(['git', '-C', repo, 'ls-files', '-z'], check=True, capture_output=True).stdout.decode().split('\0')
with zipfile.ZipFile(source, 'x', zipfile.ZIP_DEFLATED) as out:
    for name in sorted(n for n in tracked if n):
        out.write(os.path.join(repo, name), prefix + name)
print(source, len([n for n in tracked if n]), 'files')
