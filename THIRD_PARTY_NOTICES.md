# Third-party notices

## FreeHand (`freehand-ai`)

- Copyright (c) Microsoft Corporation
- License: MIT
- Upstream: https://github.com/microsoft/FreeHand
- Version used by the rootfs pipeline: 0.1.3

The MIT license text is reproduced in `LICENSE` above with the FreehandBox
copyright line; the upstream MIT terms are identical.

## proot and loader

- proot is distributed under GPL-2.0-or-later.
- `apksrc/assets/proot/` contains the Termux-built aarch64 binaries used at runtime.
- Source: https://proot-me.github.io/ and the Termux packages repository.

## talloc / libandroid-shmem

- `libtalloc.so.2`: LGPL-3.0-or-later (Samba talloc).
- `libandroid-shmem.so`: from the Termux `libandroid-shmem` package; see its
  package metadata for the exact license.

## Shizuku

- `apksrc/libs/shizuku-*.jar` are extracted from Shizuku 13.1.5 artifacts.
- Shizuku is licensed under Apache-2.0.
- Upstream: https://github.com/RikkaApps/Shizuku

## Alpine Linux / musl / Python

The generated `rootfs.tar.gz` (not committed) bundles Alpine Linux 3.20.3 with
musl, Python 3.12, and their dependencies. Each package carries its own license
inside `/usr/share/licenses` in the rootfs. The repository does not redistribute
the generated rootfs payload.

## AndroidX annotation stubs

The Shizuku jars reference `androidx.annotation`; the build only needs the
compile-time annotations and does not bundle AndroidX runtime code.
