# enriched-markdown, vendored

The Markdown engine the assistant renders its answers with on Android
(`android/src/at/quickme/prism/assistant/AssistantMarkdown.kt`). It is the same
engine T3 Code's mobile app renders chat with: Software Mansion's
[enriched-markdown](https://github.com/software-mansion-labs/react-native-enriched-markdown),
from T3's fork.

- Source: https://github.com/pingdotgg/enriched-markdown, branch `fork/t3-mobile`
- Commit: `f770272a9e1f0baca5acbcbc5cccdb1304d56139` (2026-12-02, "fix: wrap text fallback for invalid inline math")
- License: MIT, Copyright (c) 2025 Software Mansion ([LICENSE](LICENSE)). md4c
  (`cpp/enrmrkd/`) is MIT too, Copyright (c) 2016-2026 Martin Mitáš (in its
  files' headers).
- The math plugin's engine: RaTeX 0.1.15 (`io.github.erweixin:ratex-android`
  from Maven Central, as upstream's `math/build.gradle` asks; MIT, Copyright
  (c) erweixin), a native library (`libratex_ffi.so`) with the KaTeX fonts
  it bundles (SIL Open Font License 1.1).

## What is here

| Here | Upstream | What |
| --- | --- | --- |
| `cpp/enrmrkd/` | `packages/core/cpp/enrmrkd/` | md4c, the CommonMark/GFM parser |
| `cpp/parser/` | `packages/core/cpp/parser/` | the AST, the document store and the streaming session |
| `cpp/repair/` | `packages/core/cpp/repair/` | streaming repair of the unfinished tail |
| `cpp/highlight/CodeBlockLanguages.*` | `packages/core/cpp/highlight/` | a fence's language name ("py" → "Python"), nothing else of `highlight/` |
| `cpp/latex/LatexSpeech.*` | `packages/core/cpp/latex/` | how TalkBack reads a formula |
| `src/…/parser/` | `packages/enriched-markdown-android/parser/src/main/java/` | the Kotlin side of the parser |
| `src/…/markdown/` (but `compose/`, `math/`) | `packages/enriched-markdown-android/ui/src/main/java/` | the renderers, spans, segment views, spoilers, selection |
| `src/…/compose/` | `packages/enriched-markdown-android/compose/src/main/java/` | the Compose style DSL and its Material 3 style |
| `src/…/math/` | `packages/enriched-markdown-android/math/src/main/java/` | the LaTeX plugin (`$…$`, `$$…$$`), over RaTeX |
| `jni/PrismMarkdownJni.cpp` | (Prism's) | the JNI adapter |
| `Cargo.toml`, `build.rs`, `rust/lib.rs` | (Prism's) | the native library's build |

The Kotlin is upstream's own Android library, `packages/enriched-markdown-android`,
not the React Native package's `android/`: it is the engine's React Native-free
half that upstream publishes for Jetpack Compose, over the same C/C++ core. Of
the React Native package, only its streaming entry point (`jni-adapter.cpp`'s
`nativeRenderableMarkdownForStreaming`, the core's streaming session) is
carried over, into `jni/`.

## The native library

`libprism_markdown.so`, upstream's `libenriched_markdown_parser.so` (and the
React Native package's `libreact_codegen_EnrichedMarkdownTextSpec.so`)
renamed. The Kotlin Toolchain has no CMake build, so this directory is also a
Rust crate (`prism-markdown`, a cargo workspace of its own, so the
repository's workspace and the fleet's builds of it, Nix and the worker image,
never see it): `build.rs` compiles `cpp/`
and `jni/` with the `cc` crate (the NDK's clang, libc++ linked statically)
and `rust/lib.rs` exports `JNI_OnLoad`, which hands over to the adapter.
build-plugins/android-natives builds it as a cdylib for every ABI the APK
packages, as one of the `android` module's `crates` (`android/module.yaml`:
the Kotlin Toolchain packages only an app module's `jniLibs/`).

The adapter registers the natives by their upstream Kotlin names
(`RegisterNatives`), in plain JNI instead of upstream's fbjni:

- `Parser.nativeParseMarkdown(String, Md4cFlags): MarkdownASTNode?`
- `Parser.nativeRenderableForStreaming(String, Md4cFlags): String?` (new: the streaming session)
- `CodeBlockLanguages.nativeDisplayName(String): String`
- `LatexSpeech.nativeSpokenForm(String): String`

On the host, `PRISM_MARKDOWN_HOST_JNI=1 cargo rustc --lib --crate-type cdylib` here
builds it against the JDK's `jni.h` (`JAVA_HOME`), for the app's JVM test
(`android/test/MarkdownTest.kt`); without that variable a host build of the
crate is empty.

## Changes to upstream's code

Kept small, so a later version can be taken over the same way:

- `parser/Parser.kt`: loads `prism_markdown` (`isAvailable` says whether it did);
  `renderableForStreaming`, the streaming session; a rejected document or any
  `Throwable` from native code is null, not a crash.
- `cpp/parser/MD4CParser.{hpp,cpp}`: a budget for untrusted text. A document
  over 512 KB, over 48 levels deep or over 50,000 nodes is rejected (`parse()`
  returns null): every md4c callback stops the parse once the tree being built
  goes over it, so no deeper tree, and no deeper recursion over one, exists.
  Raw HTML is read as T3 Code's chat shows it (its sanitizer, GitHub's
  allowlist): md4c recognises inline HTML (no `MD_FLAG_NOHTMLSPANS`), and the
  tags T3 allows become the engine's own nodes (`<b>`/`<strong>`, `<i>`/`<em>`,
  `<s>`/`<del>`, `<u>`/`<ins>`, `<mark>`, `<sup>`, `<sub>`, `<code>`/`<kbd>`/`<samp>`,
  `<a href>` a Link, `<img src>` an Image, `<br>` a line break); a tag the
  renderer has no node for goes and its text stays, `<script>`, `<style>` and
  the like go with their content, comments go. An HTML block the renderer has
  no node for (`<details>`, `<div>`, `<video>`…) is flattened likewise: its
  text in paragraphs (whitespace collapsed, references decoded), a block tag
  between two, `<summary>` bold, `<li>` a bullet (`htmlRole`,
  `flattenHtmlBlock`). Nothing is loaded: the app renders an Image and a Link
  by its own rules. A top-level `<details>` never gets here: the app makes it
  a fold first (assistant/core/MarkdownBlocks.kt).
- `cpp/repair/RepairHandlers.cpp`: a comment only (inline HTML is read now).
- `styles/StyleConfig.kt` and `segments/TableContainerView.kt`: `StyleConfig`
  is immutable (`withParagraphStyle` returns a copy instead of mutating a
  shared override field), so rendering table cells never leaks styles into
  concurrent background renders.
- `segments/TableBudget.kt`, `segments/MarkdownSegment.kt`,
  `segments/RenderedSegment.kt`, `segments/TableContainerView.kt`, and
  `renderer/NodeRenderer.kt`: tables over 60 rows, 16 columns or 300 grid
  cells — and any table nested inside a blockquote, admonition, or list — fall
  back to a monospace code block / single text view instead of disappearing or
  building thousands of cell views on the main thread.
- `EnrichedMarkdown.kt`: `setStreaming`, which renders the streaming snapshot
  of the markdown while it arrives; renders coalesce (only the newest request
  waits, at most one job per view is queued); `onRenderResult` tells the host a
  render was rejected (including main-thread segment application and deferred
  measurement/layout failures via `SegmentRenderGuard`), which the app then
  shows as plain text; a `Throwable` doesn't end the render thread;
  `onLayoutRequest` tells the host of each layout the view asks for, which
  Compose can lose (`AssistantMarkdown.kt`).
- `TextArrivals.kt` (new), `EnrichedMarkdown.kt` and `spans/FadeInSpan.kt`:
  while the markdown arrives, what each render adds at its end fades in (not
  with animations off); upstream has this in its React Native view only.
- `MarkdownRenderDispatcher.kt`: a worker catches whatever a job throws, so a
  render error can't end the app's process.
- `AppCompatTextView`/`AppCompatImageButton` → the platform's `TextView`/`ImageButton`
  (`TextViewSetup.kt`, `AccessibleMarkdownTextView.kt`, `CodeBlockContainerView.kt`,
  `TableContainerView.kt`): the app has no AppCompat, and nothing here needs it.
- `math/`: unchanged. The Compose scope (`LatexMathPluginScope.kt`) and style
  DSL (`compose/MathStyleDsl.kt`) compile against this module's `compose/`,
  which upstream keeps `compileOnly`.
- The native method bindings: `jni/` instead of `parser/src/main/cpp/jni/` (fbjni).
  The adapter stops at the first failed JNI call or pending exception, clears
  it and returns null, and bounds its own recursion.

## Licenses in the APK

`android/assets/licenses/`: `LICENSE.enriched-markdown` (this directory's
`LICENSE`), `LICENSE.md4c` (`cpp/enrmrkd/LICENSE.md4c`, from md4c's source
headers), `LICENSE.remend` (Vercel's notice in `cpp/repair/LICENSE.remend` with
the Apache License 2.0's text), `NOTICE.enriched-markdown`, and for the math
plugin's engine `LICENSE.RaTeX`, `OFL.KaTeX` and `NOTICE.KaTeX` (RaTeX's
`licenses/SIL-OFL-1.1.txt` and `licenses/KaTeX-fonts-NOTICE.txt`).

## Left out

- Code highlighting (`code-highlight`, its grammars): code blocks are one colour.
- Images: the renderer can load them (OkHttp), but the app's plugin
  (`AssistantLinks`) renders an image as a link to it, so text from the model
  never makes the phone fetch anything.
- The React Native views, input, block slots, link pills, streaming effects
  (its fade-in; `TextArrivals.kt` is ours) and the pacer, the measurement store, and upstream's tests.

## Updating

Copy the same directories from a newer commit of `fork/t3-mobile`, apply the
changes above again, update the commit here (and RaTeX's version in
`libs.versions.toml` to what `math/build.gradle` asks), and build:
`./kotlin build -m android`, `./kotlin test -m android`.
