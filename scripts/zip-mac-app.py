"""Zip a macOS .app that was built on Windows, so that it opens on a Mac.

A plain Windows zip loses two things a Mac app needs: the "executable" flag on its programs, and its symbolic links
(Electron's framework is built from them). This writes both into the zip the way macOS expects.
On a Mac, use instead:  ditto -c -k --keepParent "Nav Cast.app" out.zip

Usage: python scripts/zip-mac-app.py "dist/Nav Cast-darwin-x64/Nav Cast.app" release/out.zip
"""
import os
import stat
import sys
import zipfile

MACHO = {b'\xcf\xfa\xed\xfe', b'\xce\xfa\xed\xfe', b'\xca\xfe\xba\xbe', b'\xfe\xed\xfa\xcf', b'\xfe\xed\xfa\xce'}


def is_program(path):
    with open(path, 'rb') as f:
        head = f.read(4)
    return head in MACHO or head[:2] == b'#!'


def entry(name, mode):
    info = zipfile.ZipInfo(name)
    info.create_system = 3                      # Unix: macOS reads the mode below
    info.external_attr = mode << 16
    return info


def main(app, out):
    base = os.path.dirname(os.path.abspath(app))
    links = programs = 0
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr(entry(os.path.basename(app) + '/', stat.S_IFDIR | 0o755), b'')
        for root, dirs, files in os.walk(app):  # symlinked folders are listed in dirs and not entered
            for name in sorted(dirs) + sorted(files):
                full = os.path.join(root, name)
                rel = os.path.relpath(full, base).replace(os.sep, '/')
                if os.path.islink(full):
                    target = os.readlink(full).replace('\\', '/')
                    assert not os.path.isabs(target) and ':' not in target, f'absolute link {rel} -> {target}'
                    z.writestr(entry(rel, stat.S_IFLNK | 0o755), target)
                    links += 1
                elif os.path.isdir(full):
                    z.writestr(entry(rel + '/', stat.S_IFDIR | 0o755), b'')
                else:
                    prog = is_program(full)
                    programs += prog
                    info = entry(rel, stat.S_IFREG | (0o755 if prog else 0o644))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    with open(full, 'rb') as f:
                        z.writestr(info, f.read())
    print(f'{out}: {links} symlinks, {programs} programs marked executable')
    assert links > 0 and programs > 0, 'no symlinks or programs found: the app was not built correctly'


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])
