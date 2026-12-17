# Emacs Mac build

Builds Emacs Mac as `build/Emacs.app` with AOT native Lisp, modules, tree-sitter,
GnuTLS, XML, RSVG and WebP. Runtime dylibs and GCC support libraries are bundled
into the app and their load paths rewritten.

## Requirements

Babashka (`bb`) and Xcode Command Line Tools:

```sh
brew install autoconf automake pkgconf texinfo gcc libgccjit \
  gnutls libxml2 tree-sitter@0.25 librsvg webp
bb build --dry-run
bb build
open build/Emacs.app
bb test
```

## Options

```sh
bb build --jobs 6
bb build --repo https://github.com/your-user/emacs-mac
bb build --sha d3e85a112a4fed550961cdf111814ab7a6b9af89
bb build --with-xwidgets --icon /path/to/icon.png
bb build --icon /path/to/icon.icns
bb build --fd-setsize 1024
bb build --no-sign      # skip final seal (ad-hoc signing still applied)
bb build --help
```

- **Xwidgets** is off unless `--with-xwidgets` is given.
- **Icons:** local `.icns`, square PNG/JPEG (1024×1024 recommended), or HTTPS URLs to those. ICNS is validated with `iconutil`; PNG/JPEG are checked for squareness and converted with `sips` and `iconutil`. An icon override removes the asset catalog and conflicting icon metadata. Without `--icon`, the upstream icon is kept.
- **Downloads:** HTTPS only, 15 s connect timeout, 120 s total, 20 MiB limit.
- **File descriptors:** default `FD_SETSIZE=10000` (with `_DARWIN_UNLIMITED_SELECT`), following the [Mac-port recommendation](https://github.com/jdtsmith/emacs-mac#self-contained). Minimum 1024. It is compile-time, so changing it needs a fresh build. It does not raise the OS open-file limit, and very large values can cost performance.

## Source

- Clones `https://github.com/jdtsmith/emacs-mac` into `emacs-source/` if absent; otherwise reuses the checkout without pulling or changing HEAD. `emacs-source/` is git-ignored.
- `--repo` sets the URL for a new clone. For an existing checkout it must match origin; move the directory aside to use another repo. New clones are shallow and cleaned up if they fail.
- Without `--sha`, the checkout's HEAD is built. `--sha` takes a full 40-digit SHA and fetches it from origin only if missing. It does not change your working files.
- `--dry-run` prints the clone/fetch steps without touching the network or filesystem.
- Tree-sitter 0.25 is selected for this checkout.

## How the build works

1. **Snapshot:** tracked files at the selected commit are copied to `build/source`, and a small macOS startup hook is added. Tracked files must be clean; untracked files are ignored. A snapshot is reused only if the revision, compiler configuration and hook match. It is built in a temp directory and published only on success.
2. **Compile:** autogen, configure, make, make install. Apple Clang builds Emacs; libgccjit compiles Lisp. GCC and libgccjit major versions must match. `-O2` is added unless `CFLAGS` already sets an optimization level. On macOS 26 with a macOS 27+ SDK, gnulib's `pipe2` fallback is selected.
3. **Environment:** build tools run without inherited include, compiler-search, pkg-config or `DYLD_*` overrides. `PKG_CONFIG_PATH` contains only the selected Homebrew formulas. `LIBRARY_PATH` is built from the Homebrew GCC/libgccjit paths; SDK libraries are omitted (Clang finds the SDK via `xcrun --show-sdk-path`). Explicit flags, `SDKROOT`, `PATH` and unrelated variables are kept. Generated flags already in `CPPFLAGS`/`LDFLAGS` are not duplicated.
4. **Bundle:** recursive dylib dependencies go to `Contents/Frameworks`, GCC archives to `Contents/Resources/gcc`, AOT Lisp to `Contents/native-lisp`. Load paths in executables, helpers and `.eln` files are rewritten relative to their loader. Universal binaries must have matching dependencies and runpaths across architectures. Missing dependencies or filename collisions fail the build. Header space is tested on disposable copies first, and a symlink audit rejects broken or escaping links.
5. **Sign:** the bundle is ad-hoc signed last (Apple Silicon requires this). Verification checks modules, native Org, TLS, tree-sitter and AOT lookup, compiles a function with an empty environment and `-Q`, and repeats after renaming the app and hiding the source. Native compilation runs under `sandbox-exec`, which blocks the Homebrew prefix.
6. **Provenance:** `build/build.edn` records compiler flags and library paths (not the full `PATH`).

To change snapshot inputs or restart an interrupted AOT build, move `build/` aside. Each install recreates `build/Emacs.app`.

## Runtime notes

- A dumped `before-init-hook` sets bundle-relative compiler library paths and `source-directory`, including with `-Q`. C sources are included for primitive navigation.
- Privacy usage strings cover Desktop, Documents, Downloads, network and removable volumes, Apple Events, camera, microphone and speech. `NSMicrophoneUsageDescription` reads `Emacs requires permission to access the Microphone.`
- No user PATH is injected.
- At startup the Mac-port entry point removes `DYLD_LIBRARY_PATH`, `DYLD_FRAMEWORK_PATH`, `DYLD_FALLBACK_LIBRARY_PATH`, `DYLD_FALLBACK_FRAMEWORK_PATH`, `DYLD_VERSIONED_LIBRARY_PATH` and `DYLD_VERSIONED_FRAMEWORK_PATH`, re-executing if any were set, so Homebrew codecs don't shadow Apple's ImageIO. Library initializers still run first. `DYLD_PRINT_LIBRARIES`, `DYLD_INSERT_LIBRARIES` and PATH are preserved. Deliberate injection can still affect Emacs.
- Running Emacs needs no Homebrew. Compiling new Lisp still needs Apple's assembler, linker and SDK.
- The app targets the build machine's architecture and macOS version.
- Preserve extended attributes when copying the bundle (Finder or `ditto`); the shell launchers rely on script signatures.

## CLI

```sh
build/Emacs.app/Contents/MacOS/bin/emacs -Q
build/Emacs.app/Contents/MacOS/bin/emacsclient --version
```

Launchers resolve symlinks and forward arguments.

## Out of scope

Developer ID signing, notarization and release packaging. No NS-port visual patches are applied.

## License

Builder code: [MIT](LICENSE). Emacs and bundled dependencies keep their own licenses.
