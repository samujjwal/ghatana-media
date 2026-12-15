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

Set `CMAKE` explicitly if CMake is installed locally but is not on `PATH`;
the build does not download toolchains.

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
./gradlew --offline --no-daemon \
  -Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE \
  -Pghatana.media.compositeScope=FOCUSED \
  -Pghatana.media.focusedModules=stt \
  :services:media:libs:java:common:test \
  --tests 'com.ghatana.media.stt.engine.native_whisper.WhisperJniRuntimeSmokeTest'
```

## Opt-in installed-model inference

The model-backed selector uses the already-installed `whisper-large-v3-turbo`
GGML file. It verifies the pinned weight SHA-256
`1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69`, loads
the v1.9.6 JNI package, transcribes generated silence, interrupts a 30-second
inference after it enters the native call, verifies the cancellation handle is
released, then confirms another inference succeeds before closing the native
context. It then opens two more native contexts sequentially, runs a short
inference in each, and verifies each closes without active cancellation handles.
It checks the local DEV inference, cancellation, retry and resource-close paths;
the synthetic input does not establish recognition quality or production
eligibility. The model manifest is identity/license-only and keeps
`productionEligible=false`.

The test skips in the default suite unless
`media.whisper.nativeInference.enabled=true` is set. `MEDIA_LOCAL_MODEL_ROOT`
defaults to `$HOME/.local/share/ghatana-media` when unset.

```sh
export JAVA_HOME=/path/to/jdk-27
export PATH="$JAVA_HOME/bin:$PATH"
export MEDIA_LOCAL_MODEL_ROOT="$HOME/.local/share/ghatana-media"
export JAVA_TOOL_OPTIONS="-Djava.library.path=$PWD/libs/java/common/build/native/whisper-jni -Dmedia.whisper.nativeInference.enabled=true"
./gradlew --offline --no-daemon \
  -Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE \
  -Pghatana.media.compositeScope=FOCUSED \
  -Pghatana.media.focusedModules=stt \
  :services:media:libs:java:common:test \
  --tests 'com.ghatana.media.stt.engine.native_whisper.WhisperJniRuntimeSmokeTest.installedLargeV3TurboRunsNativeInferenceAndReleasesContext'
```

## Optional local speech and timestamp smoke

An additional selector transcribes a caller-provided local synthetic speech
WAV through the same JNI package. It accepts only mono, signed little-endian
PCM16 WAV at 16 kHz or 24 kHz, checks the installed large-v3-turbo weight
digest, and confirms the adapter closes. With timestamps enabled, valid
ordered, bounded word timings are accepted; if token alignment is unusable,
the selector requires one of the mapper or adapter's explicit nonretryable
alignment or timestamp errors, then retries transcription without timestamps.
On the valid-timing path, it checks the timed words and uses that result's text
directly. Both paths check the normalized utterance `apple window garden`.
Set `-Dmedia.whisper.requirePositiveWordTimings=true` to require successful
word timing and reject the explicit-refusal fallback for that run. Set
`MEDIA_LOCAL_SPEECH_FIXTURE` to an existing file, for example
`/path/to/local/synthetic-speech.wav`; the test does not create, copy, or store
the fixture. The selector is disabled by default and requires
`-Dmedia.whisper.nativeSpeechFixture.enabled=true`. To select another
manifest-admitted language, set `media.whisper.nativeSpeechFixture.language`
and `media.whisper.nativeSpeechFixture.expectedText`; defaults are `en` and
`apple window garden`. Transcript comparison preserves Unicode letters and
accent marks while normalizing punctuation and spacing, so shell-safe Spanish
expected text may use underscores, for example
`gracias_por_su_atención_y_hasta_la_próxima`.

This is local DEV inference evidence only. Keep the input synthetic and local;
the model manifest establishes artifact identity/license only and keeps
`productionEligible=false`. The test does not qualify recognition quality or
production use.

```sh
export JAVA_HOME=/path/to/jdk-27
export PATH="$JAVA_HOME/bin:$PATH"
export MEDIA_LOCAL_MODEL_ROOT="$HOME/.local/share/ghatana-media"
export MEDIA_LOCAL_SPEECH_FIXTURE="/path/to/local/synthetic-speech.wav"
export JAVA_TOOL_OPTIONS="-Djava.library.path=$PWD/libs/java/common/build/native/whisper-jni -Dmedia.whisper.nativeSpeechFixture.enabled=true"
./gradlew --offline --no-daemon \
  -Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE \
  -Pghatana.media.compositeScope=FOCUSED \
  -Pghatana.media.focusedModules=stt \
  :services:media:libs:java:common:test \
  --tests 'com.ghatana.media.stt.engine.native_whisper.WhisperJniRuntimeSmokeTest.installedLargeV3TurboTranscribesLocalSpeechAndChecksFailClosedTiming'
```

## Offline tiny checkpoint export and JNI verification

For the review-only tiny candidate, use the existing private official OpenAI
checkpoint and its pinned `mel_filters.npz` and `multilingual.tiktoken` from
`config/qualification/wave2-reference-candidates.v1.json`. Use the same
whisper.cpp checkout as the JNI build. The exporter snapshots and checks
each input before loading the checkpoint. It publishes only the byte-exact
output and refuses an altered cache file. Linux x86_64 with Python 3.12,
Torch 2.15.0 and NumPy 2.5.4 produced the pinned GGML output.

```sh
export MEDIA_WHISPER_TINY_GGML="$("$VISION_VENV/bin/python" -I scripts/qualification/export_whisper_tiny.py \
  --checkpoint "$PRIVATE_ROOT/tiny.pt" --assets "$PRIVATE_ROOT/whisper/assets" \
  --converter "$WHISPER_CPP_ROOT/models/convert-pt-to-ggml.py" --destination "$PRIVATE_ROOT")"
export MEDIA_LOCAL_SPEECH_FIXTURE="$PRIVATE_ROOT/local.wav"
ffmpeg -nostdin -n -loglevel error -f lavfi \
  -i "flite=text='The weather is clear today. This is a local model check.':voice=slt" \
  -ar 16000 -ac 1 -c:a pcm_s16le "$MEDIA_LOCAL_SPEECH_FIXTURE"
export JAVA_TOOL_OPTIONS="-Djava.library.path=$PWD/libs/java/common/build/native/whisper-jni -Dmedia.whisper.tinySpeechFixture.enabled=true -Dmedia.whisper.nativeSpeechFixture.expectedText=The_weather_is_clear_today_This_is_a_local_model_check"
./gradlew --offline --no-daemon \
  -Pghatana.media.dependencyProfile=DEV_SOURCE_COMPOSITE \
  -Pghatana.media.compositeScope=FOCUSED -Pghatana.media.focusedModules=stt \
  :services:media:libs:java:common:test \
  --tests '*WhisperJniRuntimeSmokeTest.exportedTinyTranscribesLocalSpeechAndChecksFailClosedTiming'
```

Use a private, owner-only `PRIVATE_ROOT` outside the checkout. The smoke checks
the known synthetic text and accepts an explicit invalid-timing refusal only
when a text-only retry succeeds. Add `-Dmedia.whisper.requirePositiveWordTimings=true`
to require positive timings. Neither mode establishes independent speech quality.

For a strict timing check, keep the same exported model, replace the input and
options as follows, then repeat the Gradle selector above. The silence before
and after the phrase gives the decoder room to bound the first and last words.

```sh
export MEDIA_LOCAL_SPEECH_FIXTURE="$PRIVATE_ROOT/kal.wav"
ffmpeg -nostdin -n -loglevel error -f lavfi \
  -i "flite=text='Apple window garden':voice=kal" \
  -af 'adelay=500,apad=pad_dur=0.5' -ar 16000 -ac 1 -c:a pcm_s16le "$MEDIA_LOCAL_SPEECH_FIXTURE"
export JAVA_TOOL_OPTIONS="-Djava.library.path=$PWD/libs/java/common/build/native/whisper-jni -Dmedia.whisper.tinySpeechFixture.enabled=true -Dmedia.whisper.nativeSpeechFixture.expectedText=apple_window_garden -Dmedia.whisper.requirePositiveWordTimings=true"
```
