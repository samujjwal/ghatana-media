ROOT := $(abspath ../..)
SOURCE := $(ROOT)/src/main/native/whisper_jni.cpp
OUTPUT_DIR ?= $(ROOT)/build/native/whisper-jni
OUTPUT := $(OUTPUT_DIR)/libghatana_whisper_jni.so

CXX ?= c++
JAVA_HOME ?= $(shell dirname "$$(dirname "$$(readlink -f "$$(command -v javac)")")")
WHISPER_CPP_ROOT ?=
WHISPER_CPP_LIB_DIR ?= $(WHISPER_CPP_ROOT)/build/bin
WHISPER_CPP_INCLUDE_DIR ?= $(WHISPER_CPP_ROOT)/include
WHISPER_CPP_GGML_INCLUDE_DIR ?= $(WHISPER_CPP_ROOT)/ggml/include

.PHONY: all build abi clean

all: build abi

build: $(OUTPUT)

$(OUTPUT): $(SOURCE)
	@test -n "$(WHISPER_CPP_ROOT)" || (echo "Set WHISPER_CPP_ROOT to a local whisper.cpp checkout" >&2; exit 2)
	@test -f "$(WHISPER_CPP_INCLUDE_DIR)/whisper.h" || (echo "Missing whisper.h under $(WHISPER_CPP_INCLUDE_DIR)" >&2; exit 2)
	@test -f "$(WHISPER_CPP_GGML_INCLUDE_DIR)/ggml.h" || (echo "Missing ggml.h under $(WHISPER_CPP_GGML_INCLUDE_DIR)" >&2; exit 2)
	@test -f "$(WHISPER_CPP_LIB_DIR)/libwhisper.so" || (echo "Missing libwhisper.so under $(WHISPER_CPP_LIB_DIR)" >&2; exit 2)
	@test -f "$(JAVA_HOME)/include/jni.h" || (echo "Missing JNI headers under $(JAVA_HOME)" >&2; exit 2)
	@mkdir -p "$(OUTPUT_DIR)"
	$(CXX) -std=c++17 -O2 -fPIC -Wall -Wextra -Werror -shared \
		-I"$(JAVA_HOME)/include" -I"$(JAVA_HOME)/include/linux" \
		-I"$(WHISPER_CPP_INCLUDE_DIR)" -I"$(WHISPER_CPP_GGML_INCLUDE_DIR)" "$(SOURCE)" \
		-L"$(WHISPER_CPP_LIB_DIR)" -Wl,-rpath,"$(WHISPER_CPP_LIB_DIR)" \
		-Wl,-soname,libghatana_whisper_jni.so -lwhisper -o "$(OUTPUT)"

abi: $(OUTPUT)
	@set -eu; symbols="$$(nm -D --defined-only "$(OUTPUT)")"; \
	for symbol in \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1init_1from_1file \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1free \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1full; do \
	  printf '%s\n' "$$symbols" | grep -F "$$symbol" >/dev/null || { echo "Missing JNI export: $$symbol" >&2; exit 1; }; \
	done; \
	readelf -d "$(OUTPUT)" | grep -F 'libwhisper.so.1' >/dev/null || { echo "Bridge does not link the whisper.cpp ABI" >&2; exit 1; }; \
	echo "Whisper JNI ABI exports verified: 3 native methods"

clean:
	rm -f "$(OUTPUT)"
