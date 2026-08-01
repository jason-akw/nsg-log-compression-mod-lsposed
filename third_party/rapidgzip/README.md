# rapidgzip 0.16.0 vendored sources

This directory contains the header-only source trees needed to build
[`mxmlnkn/rapidgzip`](https://github.com/mxmlnkn/rapidgzip) as the module's
Android ARM64 GZIP reader.

- rapidgzip tag: `rapidgzip-v0.16.0`
- rapidgzip commit: `d2350e9c9ba54398cd64e45bfc8c631beec017f0`
- librapidarchive commit: `1221a30bb548b305a69e5715f2bc348ba37ac243`
- included source trees: `core`, `filereader`, `huffman`, `indexed_bzip2`, and
  `rapidgzip`
- excluded upstream content: tools, Python bindings, benchmarks, test data,
  result archives, rpmalloc, ISA-L, and bundled zlib variants

The JNI target links Android's platform `libz` and compiles the selected
upstream headers as C++17. The copied upstream source files are unmodified.
The upstream Apache-2.0 and MIT license texts are included beside this file.
