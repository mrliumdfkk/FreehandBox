#!/usr/bin/env python3
"""Extract .so files from Termux .deb packages.

A .deb is an `ar` archive whose payload member is data.tar.xz or data.tar.gz.
The `ar` binary is absent on this machine, so we parse the archive by hand.

ar format: 8-byte magic "!<arch>\n", then a series of 60-byte headers:
  0..15   member name (may end with "/")
  16..27  mtime (decimal ascii)
  28..33  uid
  34..39  gid
  40..47  mode (octal ascii)
  48..57  size (decimal ascii)
  58..59  magic "`\n"
followed by `size` bytes of payload, padded to a 2-byte boundary.

Usage:
    python3 -I extract-deb.py <deb> <outdir>
"""
import os
import sys
import tarfile

AR_MAGIC = b"!<arch>\n"
HDR_SIZE = 60


def parse_ar(path):
    """Yield (name, bytes) for each member of an ar archive."""
    with open(path, "rb") as fh:
        magic = fh.read(8)
        if magic != AR_MAGIC:
            raise ValueError(f"{path}: not an ar archive (magic {magic!r})")
        while True:
            hdr = fh.read(HDR_SIZE)
            if len(hdr) < HDR_SIZE:
                break
            name = hdr[0:16].decode("ascii", "replace").rstrip()
            size = int(hdr[48:58].decode("ascii", "replace").strip() or "0")
            payload = fh.read(size)
            if len(payload) < size:
                break
            # members are padded to an even offset
            if size % 2:
                fh.read(1)
            # data member name may end with "/" (System V style)
            if name.endswith("/"):
                name = name[:-1]
            yield name, payload


def main():
    if len(sys.argv) != 3:
        print("usage: extract-deb.py <deb> <outdir>", file=sys.stderr)
        return 2
    deb, outdir = sys.argv[1], sys.argv[2]

    # find the data.tar member
    data = None
    for name, payload in parse_ar(deb):
        if name == "data.tar.xz":
            data = ("xz", payload)
            break
        if name == "data.tar.gz":
            data = ("gz", payload)
            break
        if name == "data.tar":
            data = (None, payload)
            break
    if data is None:
        raise SystemExit(f"{deb}: no data.tar member found")

    os.makedirs(outdir, exist_ok=True)
    members = []
    with tarfile.open(fileobj=__import__("io").BytesIO(data[1]),
                      mode="r:" + (data[0] or "")) as tf:
        for m in tf.getmembers():
            # only pull regular files that are .so or versioned .so.*
            base = os.path.basename(m.name)
            if not m.isfile():
                continue
            if not (".so" in base):
                continue
            fh = tf.extractfile(m)
            if fh is None:
                continue
            outpath = os.path.join(outdir, base)
            with open(outpath, "wb") as w:
                w.write(fh.read())
            members.append(outpath)

    if members:
        for p in members:
            print(f"  extracted {p} ({os.path.getsize(p)} bytes)")
    else:
        print(f"  !! no .so members found in {deb}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
