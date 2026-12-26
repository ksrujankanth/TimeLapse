# LibRaw (vendored)

This directory contains an unmodified source copy of **LibRaw 0.21.3**, used by
`raw_jni.cpp` to decode camera RAW files (DNG, CR2/CR3, NEF/NRW, ARW/SR2/SRF, ORF,
RW2, RAF, PEF, X3F, 3FR, IIQ, RWL, ...).

- Upstream: https://www.libraw.org/ and https://github.com/LibRaw/LibRaw
- Release archive: https://www.libraw.org/data/LibRaw-0.21.3.tar.gz
- License: dual LGPL-2.1 or CDDL-1.0; see `LICENSE.LGPL` and `LICENSE.CDDL`.
- Copyright (C) 2008-2021 LibRaw LLC, plus the dcraw-derived portions documented
  in `COPYRIGHT` and `README.md`.

The source is vendored rather than pulled as a prebuilt `.so` so the app can
build it with the same NDK/16 KB page-size toolchain as the rest of the native
code, and so the LGPL source-availability requirement is satisfied by this tree.

Local build configuration is in `CMakeLists.txt`:

- `LIBRAW_NOTHREADS` (single-threaded; the app already decodes off the UI thread)
- no `USE_JPEG` / `USE_ZLIB` / `USE_LCMS` (LibRaw's own lossless-JPEG decoder
  handles normal camera RAW main images; Android has no system libjpeg headers)
- no OpenMP (avoids competing with the render thread on a phone)

Do not edit the LibRaw sources unless the change is recorded with the app change
that required it. `raw_jni.cpp` is the only integration point.
