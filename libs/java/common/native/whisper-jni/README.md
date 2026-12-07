# Media whisper.cpp JNI bridge

This optional native bridge implements the Media JNI methods for the pinned
`whisper.cpp` release `v1.9.6` at commit
`96ec4d9823e9d0211944172da35f9f29134af990`. The pin is build provenance only;
it does not admit a model or qualify the provider. Media's JNI bridge has a
distinct library name from upstream `libwhisper`. The bridge serializes
inference per model context because a shared whisper.cpp context is not safe
for concurrent `whisper_full` calls.

Build from an already available, clean checkout at the exact pinned tag and a
JDK with JNI headers:

```sh
make -C libs/java/common/native/whisper-jni \
  WHISPER_CPP_ROOT=/path/to/whisper.cpp \
  WHISPER_CPP_TARGET_TRIPLE=x86_64-linux-gnu \
  JAVA_HOME=/path/to/jdk
```

The Makefile checks for modified, untracked, or uninitialized-submodule source
on every invocation. It rebuilds through an out-of-tree CMake wrapper when the
pinned source or build configuration changes, and verifies the packaged hashes,
linkage, and relocation on every `make build`. The wrapper disables
development-version and host-native CPU flags, and it places the upstream
shared runtime and Media bridge in one package. The bridge and runtime use
`$ORIGIN` RUNPATHs, so the package can be moved after building without retaining
the source checkout or its build directory. Run `make clean` to force a fresh
native package build. Linux system libraries such as glibc and the C++ runtime
remain host dependencies.

The initial package supports Linux x86_64 only. Build output is under
`libs/java/common/build/native/whisper-jni/`; set `java.library.path` to that
directory. The package includes `lib/` with the pinned `libwhisper` and ggml
shared libraries plus `build-info.properties` containing the pin, target,
compiler, and runtime hashes. The build verifies JNI exports, the linked
whisper ABI, relocatable RUNPATHs, and resolved runtime dependencies. It does
not download or admit models, voices, or provider profiles.

## Opt-in bridge smoke

After building the package, the maintained smoke test can load the actual JNI
bridge without a model. It checks invalid model-path handling, `free(0)`, native
cancellation allocation/cancel/free, rejection of a zero cancellation handle
and an invalid context; it does not run inference or qualify a model or provider.
The test skips in the default suite unless `media.whisper.nativeSmoke.enabled=true`
is set.

From the repository root, use JDK 27 and the built package path:

```sh
export JAVA_HOME=/path/to/jdk-27
export PATH="$JAVA_HOME/bin:$PATH"
export JAVA_TOOL_OPTIONS="-Djava.library.path=$PWD/libs/java/common/build/native/whisper-jni -Dmedia.whisper.nativeSmoke.enabled=true"
./gradlew --no-daemon :services:media:libs:java:common:test \
  --tests 'com.ghatana.media.stt.engine.native_whisper.WhisperJniRuntimeSmokeTest'
```
