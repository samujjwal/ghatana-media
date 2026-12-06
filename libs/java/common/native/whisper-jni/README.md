# Media whisper.cpp JNI bridge

This optional native bridge implements the three existing `WhisperCppAdapter`
native methods. It keeps Media's JNI library name distinct from upstream
`libwhisper`, which does not export those Java methods. The bridge serializes
inference per model context because whisper.cpp documents `whisper_full` as
not thread-safe for a shared context.

Build against an already available local whisper.cpp checkout and JDK headers:

```sh
make -C libs/java/common/native/whisper-jni \
  WHISPER_CPP_ROOT=/path/to/whisper.cpp \
  JAVA_HOME=/path/to/jdk
```

This produces the bridge under `libs/java/common/build/native/whisper-jni/`
and checks its exact JNI exports and whisper.cpp shared-library dependency.
Put that output directory on `java.library.path`; the whisper.cpp library
directory must remain available to the dynamic linker. The build does not
download or admit a model, voice, or provider profile.
