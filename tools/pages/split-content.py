"""Sorts the unpacked desktop RPM's files into the packages the dnf repository offers (docs/modules/updates.md §4.2).

usage: split-content.py <root> <out>   moves the files into <out>/<package>/ and writes <out>/<package>.files (rpm's
%files list) and <out>/<package>.content

The content is a hash of what the files hold. A jar counts by its entries, without their timestamps: every build writes
new ones, and a library that differs in nothing else must not be downloaded again.
"""
import hashlib
import os
import re
import sys
import zipfile

LIB = "opt/yapyap/lib/"

# The first match wins; what matches nothing changes with every release and belongs to yapyap.
RULES = [
    # The Java runtime and the large libraries, which only a version bump changes.
    ("yapyap-runtime", LIB + r"(runtime/.*|app/libskiko-.*)"),
    ("yapyap-runtime", LIB + r"app/(webrtc-java|skiko-awt|bcprov|resource-lib-tor|resource-geoip|sqlite-jdbc|jna|jnativehook)-.*\.jar"),
    # Our own modules; some libraries have a core-jvm too, with a version in the name.
    ("yapyap", LIB + r"app/((core|composeApp)-jvm(-[0-9a-f]+)?|classpath)\.jar"),
    # Every other library: ProGuard keeps only what the app uses of one, so our own changes can change it.
    ("yapyap-libs", LIB + r"app/.*\.jar"),
]


def package_of(path):
    return next((name for name, pattern in RULES if re.fullmatch(pattern, path)), "yapyap")


def content_of(file):
    if os.path.islink(file):
        return "link " + os.readlink(file)
    if file.endswith(".jar"):
        with zipfile.ZipFile(file) as jar:
            entries = sorted((i.filename, hashlib.sha256(jar.read(i)).hexdigest()) for i in jar.infolist())
        return "jar " + hashlib.sha256(repr(entries).encode()).hexdigest()
    with open(file, "rb") as f:
        return "file " + hashlib.file_digest(f, "sha256").hexdigest()


root, out = sys.argv[1:]
packages = {"yapyap": [], "yapyap-libs": [], "yapyap-runtime": []}
empty = []
for folder, folders, names in os.walk(root):
    if not folders and not names:
        empty.append(os.path.relpath(folder, root))
    for name in names:
        path = os.path.relpath(os.path.join(folder, name), root)
        packages[package_of(path)].append(path)

for package, paths in packages.items():
    if not paths:
        sys.exit(f"The desktop RPM holds nothing for {package}: do the rules above still fit it?")
    # Each package owns the folders below /opt/yapyap that it has files in, so removing it leaves none behind.
    folders = set()
    for path in paths:
        while (path := os.path.dirname(path)).startswith("opt/yapyap"):
            folders.add(path)
    if package == "yapyap":
        # jpackage's launcher looks for libapplauncher.so and for these two folders in the file list of the package it
        # belongs to itself, and does not start without them.
        folders |= {LIB + "app", LIB + "runtime", *empty}
    for folder in folders:
        os.makedirs(os.path.join(out, package, folder), exist_ok=True)
    listing = "".join([f'%dir "/{folder}"\n' for folder in sorted(folders)] + [f'"/{path}"\n' for path in sorted(paths)])
    with open(f"{out}/{package}.files", "w") as f:
        f.write(listing)
    content = hashlib.sha256(listing.encode())
    for path in sorted(paths):
        file = os.path.join(root, path)
        content.update(f"{path} {os.lstat(file).st_mode:o} {content_of(file)}\n".encode())
    with open(f"{out}/{package}.content", "w") as f:
        f.write(content.hexdigest())
    for path in paths:
        os.renames(os.path.join(root, path), os.path.join(out, package, path))
