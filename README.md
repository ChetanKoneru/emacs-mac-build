# Emacs Mac build

Build Emacs Mac as `build/Emacs.app`, with AOT native Lisp, modules, tree-sitter,
GnuTLS, XML, RSVG and WebP. The builder clones
`https://github.com/jdtsmith/emacs-mac` into `emacs-source/` if absent and reuses
that checkout when present. Homebrew supplies build dependencies; runtime dylibs
and GCC support libraries are copied into the app and their load paths are rewritten.

Requires Babashka (`bb`) and Xcode Command Line Tools:

```sh
brew install autoconf automake pkgconf texinfo gcc libgccjit \
  gnutls libxml2 tree-sitter@0.25 librsvg webp
bb build --dry-run
bb build
open build/Emacs.app
bb test
```

Options:

```sh
bb build --jobs 6
bb build --repo https://github.com/your-user/emacs-mac
bb build --sha d3e85a112a4fed550961cdf111814ab7a6b9af89
bb build --with-xwidgets --icon /path/to/icon.png
bb build --icon /path/to/icon.icns
bb build --fd-setsize 1024
```

Xwidgets is off unless `--with-xwidgets` is present. Icons may be local ICNS files,
square PNG/JPEG images (1024 × 1024 recommended), or HTTPS URLs for those icon
formats. Downloads and redirects require HTTPS, with a 15-second connection
timeout, a 120-second total timeout, and a 20 MiB size limit. ICNS files are
validated by decoding with `iconutil` before copying; PNG/JPEG images are checked
for square dimensions and converted with `sips` and `iconutil`.
An icon override removes any existing asset catalog and conflicting
icon metadata so macOS uses the custom icon. Without `--icon`, the upstream
icon is preserved.

File-descriptor capacity defaults to 10000, following the
[Mac-port recommendation](https://github.com/jdtsmith/emacs-mac#self-contained)
and the [NS builder's default](https://github.com/jimeh/build-emacs-for-macos#build-script),
to leave room for LSP servers and other connections. The build defines
`FD_SETSIZE=10000` and `_DARWIN_UNLIMITED_SELECT`. Override with `--fd-setsize N`
(minimum 1024). This is a compile-time setting; changing it requires a fresh
build. It does not raise the operating system's open-file limit. Larger values
can carry a performance cost, as the Mac-port README notes.

`--no-sign`
skips the final app seal; rewritten Mach-O code still receives the ad-hoc signatures
required by Apple Silicon. `--help` lists the arguments.

`--repo URL` selects the repository for a new clone; it defaults to
`https://github.com/jdtsmith/emacs-mac`. An existing `emacs-source/` checkout is
reused without pulling or changing its HEAD. An explicit `--repo` must match
its origin; move the directory aside to use another repository. New clones
are shallow, and failed clones are cleaned up.

Without `--sha`, the builder uses the checkout's HEAD. `--sha` selects a full
40-digit commit SHA and fetches it from origin only when missing locally. It
does not check out that commit or change your working files. `--repo` and
`--sha` can be combined. `--dry-run` prints clone/fetch steps without network
access or filesystem changes. `emacs-source/` is ignored by Git.

The builder stages source under `build/source`, installs a
small macOS startup hook in that copy, then runs autogen, configure, make and
make install. Snapshots use tracked files at the selected commit. Tracked files must be
clean; untracked files are excluded from the snapshot and do not prevent a build.
A snapshot is reused only when source revision, compiler configuration and
startup hook match. Snapshot creation uses
a temporary directory and publishes the snapshot only after its preparation
succeeds. Move `build/` aside to change those inputs or restart an interrupted
AOT build. Each install recreates `build/Emacs.app`.

Apple Clang builds Emacs and libgccjit compiles Lisp. The builder checks that GCC
and libgccjit major versions match. It adds `-O2` when inherited `CFLAGS` contains
no optimization flag, and respects explicit flags such as `-O0` or `-O3`. On a
macOS 26 host with a macOS 27-or-newer SDK it selects gnulib's `pipe2` fallback.
Tree-sitter 0.25 is selected for this checkout.
Build-time `LIBRARY_PATH` is constructed from the selected Homebrew GCC and
libgccjit directories and GCC support archive locations; inherited entries are
ignored. SDK libraries are intentionally omitted from `LIBRARY_PATH`; Apple
Clang finds the selected SDK, whose path can be inspected with
`xcrun --show-sdk-path`.
Build, bundling and packaging tools run without inherited include-path,
compiler-search, pkg-config-search or `DYLD_*` overrides. `PKG_CONFIG_PATH` contains only the
selected Homebrew formula directories. The snapshot stamp records this filter
policy, requiring a fresh build when it changes. Explicit compiler/linker flags,
the selected `SDKROOT`, PATH and unrelated environment variables are preserved.
Generated include/link flags already present in inherited `CPPFLAGS`
or `LDFLAGS` are not added again. Other inherited flags, including quoted values
and repeated paired options, are preserved.

The app contains recursive dylib dependencies under `Contents/Frameworks`, GCC
archives/objects under `Contents/Resources/gcc`, and AOT Lisp under
`Contents/native-lisp`. Dependencies in executables, helpers and `.eln` files are
rewritten relative to their loader. Universal images are accepted when their
dependency commands and runpaths match across architectures; differing layouts
are rejected. Unresolved dependencies or filename collisions fail the build.
Before changing bundle contents, the builder tries the required load-command
edits on disposable copies to catch insufficient Mach-O header space. A separate
symlink audit rejects broken links and links that escape the app. No NS-port
visual patches are applied.

A dumped `before-init-hook` sets bundle-relative compiler library paths and
`source-directory`, including with `-Q`. C sources are included for
primitive navigation. The app carries nine privacy usage descriptions for file
access in Desktop, Documents, Downloads, network and removable volumes, plus
Apple-event automation, camera, microphone and speech recognition. These cover
file editing and user-invoked integrations; unrelated personal-data and device
keys are omitted. `NSMicrophoneUsageDescription` retains the requested text:
`Emacs requires permission to access the Microphone.` No user PATH is injected.

The staged Mac-port entry point removes six inherited loader search variables:
`DYLD_LIBRARY_PATH`, `DYLD_FRAMEWORK_PATH`, `DYLD_FALLBACK_LIBRARY_PATH`,
`DYLD_FALLBACK_FRAMEWORK_PATH`, `DYLD_VERSIONED_LIBRARY_PATH` and
`DYLD_VERSIONED_FRAMEWORK_PATH`. When any is present, it re-executes before GUI
initialization so Homebrew codecs cannot override Apple's ImageIO libraries
while loading toolbar TIFF images. PATH, upstream login-shell startup and other
variables are preserved, including `DYLD_PRINT_LIBRARIES` and
`DYLD_INSERT_LIBRARIES`. No shell command prefix is needed for normal
`Emacs -Q` launches. This is a startup compatibility workaround: library
initializers run before the cleanup, and again after a restart. Deliberate library
injection can still affect Emacs.

The bundle is ad-hoc signed after its contents are finalized. Verification checks
modules, native Org loading, TLS, tree-sitter and AOT lookup, then compiles a Lisp
function with an empty environment and `-Q`, bypassing the Mac-port login-shell
reinvocation so shell startup files cannot repopulate that environment.
It repeats checks after renaming the
app and hiding the staged source, and uses `sandbox-exec` to deny access to the
Homebrew prefix during native compilation. Build provenance is in
`build/build.edn`. It records compiler flags and library paths but omits the
build's full `PATH`.

The CLI launcher resolves symlinks and forwards arguments to the app executable:

```sh
build/Emacs.app/Contents/MacOS/bin/emacs -Q
build/Emacs.app/Contents/MacOS/bin/emacsclient --version
```

Running Emacs does not require Homebrew; compiling new Lisp still requires Apple's
assembler/linker and SDK. The app targets the build machine's architecture and
macOS environment. Developer ID signing, notarization and release packaging are
outside this local builder. Preserve extended attributes when copying the signed
bundle, for example with Finder or `ditto`, because its shell launchers use script
signatures.

Build/install behavior follows [railwaycat PR #419](https://github.com/railwaycat/homebrew-emacsmacport/pull/419/files).
Runtime bundling and startup patterns are adapted from the local
`build-emacs-for-macos` project.

The builder's code is licensed under [MIT](LICENSE). Emacs and bundled
dependencies retain their own licenses.
