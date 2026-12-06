ROOT := $(abspath ../..)
PACKAGE_ROOT := $(abspath .)
SOURCE := $(ROOT)/src/main/native/whisper_jni.cpp
OUTPUT_DIR ?= $(ROOT)/build/native/whisper-jni
OUTPUT := $(OUTPUT_DIR)/libghatana_whisper_jni.so
PACKAGE_LIB_DIR := $(OUTPUT_DIR)/lib
UPSTREAM_BUILD_DIR := $(OUTPUT_DIR)/upstream-build

CXX ?= c++
CC ?= cc
CMAKE ?= cmake
JAVA_HOME ?= $(shell dirname "$$(dirname "$$(readlink -f "$$(command -v javac)")")")
WHISPER_CPP_ROOT ?=
WHISPER_CPP_VERSION := v1.9.6
WHISPER_CPP_COMMIT := 96ec4d9823e9d0211944172da35f9f29134af990
WHISPER_CPP_TARGET_TRIPLE ?= x86_64-linux-gnu
WHISPER_CPP_JOBS ?= 2
HOST_TARGET_TRIPLE := $(shell $(CXX) -dumpmachine 2>/dev/null)
HOST_ARCH := $(shell uname -m)
BUILD_CONFIG_ID := $(shell { printf '%s\n' '$(WHISPER_CPP_COMMIT)' '$(WHISPER_CPP_TARGET_TRIPLE)' '$(CC)' '$(CXX)' '$(CMAKE)' '$(CFLAGS)' '$(CXXFLAGS)' 'Release' 'BUILD_SHARED_LIBS=ON' 'WHISPER_BUILD_IS_DEV=OFF' 'GGML_NATIVE=OFF'; $(CC) --version 2>/dev/null | head -n 1; $(CXX) --version 2>/dev/null | head -n 1; $(CMAKE) --version 2>/dev/null | head -n 1; } | sha256sum | cut -c1-16)
UPSTREAM_STAMP := $(OUTPUT_DIR)/upstream-$(BUILD_CONFIG_ID).stamp

.PHONY: all build preflight upstream abi clean

all: build

build: $(OUTPUT) abi

preflight:
	@test "$(HOST_ARCH)" = "x86_64" || (echo "Whisper JNI is pinned to x86_64; got $(HOST_ARCH)" >&2; exit 2)
	@test "$(HOST_TARGET_TRIPLE)" = "$(WHISPER_CPP_TARGET_TRIPLE)" || (echo "Compiler target $(HOST_TARGET_TRIPLE) does not match pinned target $(WHISPER_CPP_TARGET_TRIPLE)" >&2; exit 2)
	@test -n "$(WHISPER_CPP_ROOT)" || (echo "Set WHISPER_CPP_ROOT to the pinned whisper.cpp checkout" >&2; exit 2)
	@test "$$(git -C "$(WHISPER_CPP_ROOT)" rev-parse HEAD 2>/dev/null)" = "$(WHISPER_CPP_COMMIT)" || (echo "whisper.cpp checkout must be $(WHISPER_CPP_VERSION) ($(WHISPER_CPP_COMMIT))" >&2; exit 2)
	@test "$$(git -C "$(WHISPER_CPP_ROOT)" describe --tags --exact-match HEAD 2>/dev/null)" = "$(WHISPER_CPP_VERSION)" || (echo "whisper.cpp checkout must be at exact tag $(WHISPER_CPP_VERSION)" >&2; exit 2)
	@test -z "$$(git -C "$(WHISPER_CPP_ROOT)" status --porcelain --untracked-files=all --ignore-submodules=none)" || (echo "whisper.cpp checkout must be clean, including submodule changes" >&2; exit 2)
	@if git -C "$(WHISPER_CPP_ROOT)" submodule status --recursive 2>/dev/null | grep -Eq '^[+-U]'; then echo "whisper.cpp submodules must be initialized at their pinned commits" >&2; exit 2; fi
	@test -f "$(WHISPER_CPP_ROOT)/CMakeLists.txt" || (echo "Missing whisper.cpp CMakeLists.txt" >&2; exit 2)
	@test -f "$(JAVA_HOME)/include/jni.h" || (echo "Missing JNI headers under $(JAVA_HOME)" >&2; exit 2)
	@root="$$(realpath "$(WHISPER_CPP_ROOT)")"; output="$$(realpath -m "$(OUTPUT_DIR)")"; \
	case "$$output/" in "$$root/"*) echo "Native output must be outside the pinned source checkout" >&2; exit 2;; esac


# Build into a fresh out-of-tree directory when the pinned source or build
# configuration changes. The order-only preflight still verifies source
# cleanliness for every make invocation without forcing needless rebuilds.
upstream: $(UPSTREAM_STAMP)

$(UPSTREAM_STAMP): Makefile CMakeLists.txt | preflight
	rm -rf "$(UPSTREAM_BUILD_DIR)" "$(PACKAGE_LIB_DIR)"
	mkdir -p "$(UPSTREAM_BUILD_DIR)" "$(PACKAGE_LIB_DIR)"
	$(CMAKE) -S "$(PACKAGE_ROOT)" -B "$(UPSTREAM_BUILD_DIR)" \
		-DCMAKE_C_COMPILER="$(CC)" -DCMAKE_CXX_COMPILER="$(CXX)" \
		-DWHISPER_CPP_ROOT="$(WHISPER_CPP_ROOT)" -DCMAKE_BUILD_TYPE=Release
	$(CMAKE) --build "$(UPSTREAM_BUILD_DIR)" --config Release --parallel "$(WHISPER_CPP_JOBS)" --target whisper
	@set -eu; find "$(UPSTREAM_BUILD_DIR)/bin" -maxdepth 1 \( -type f -o -type l \) \( -name 'libwhisper.so*' -o -name 'libggml*.so*' \) -exec cp -a -t "$(PACKAGE_LIB_DIR)" -- {} +; \
	test -f "$(PACKAGE_LIB_DIR)/libwhisper.so" || { echo "Pinned build did not produce libwhisper.so" >&2; exit 2; }; \
	readelf -d "$(PACKAGE_LIB_DIR)/libwhisper.so" | grep -F 'Library runpath: [$$ORIGIN]' >/dev/null || { echo "libwhisper RUNPATH is not relocatable" >&2; exit 2; }; \
	(cd "$(PACKAGE_LIB_DIR)" && find . -maxdepth 1 \( -type f -o -type l \) -name '*.so*' -print0 | sort -z | xargs -0 sha256sum) > "$(OUTPUT_DIR)/runtime.sha256"; \
	printf '%s\n' '$(WHISPER_CPP_COMMIT)' '$(BUILD_CONFIG_ID)' > "$(UPSTREAM_STAMP)"

$(OUTPUT): $(SOURCE) Makefile CMakeLists.txt $(UPSTREAM_STAMP) | preflight
	@test -f "$(WHISPER_CPP_ROOT)/include/whisper.h" || (echo "Missing whisper.h under $(WHISPER_CPP_ROOT)/include" >&2; exit 2)
	@test -f "$(WHISPER_CPP_ROOT)/ggml/include/ggml.h" || (echo "Missing ggml.h under $(WHISPER_CPP_ROOT)/ggml/include" >&2; exit 2)
	mkdir -p "$(OUTPUT_DIR)"
	$(CXX) -std=c++17 -O2 -fPIC -Wall -Wextra -Werror -shared \
		'-DMEDIA_WHISPER_CPP_VERSION="$(patsubst v%,%,$(WHISPER_CPP_VERSION))"' \
		-I"$(JAVA_HOME)/include" -I"$(JAVA_HOME)/include/linux" \
		-I"$(WHISPER_CPP_ROOT)/include" -I"$(WHISPER_CPP_ROOT)/ggml/include" "$(SOURCE)" \
		-L"$(PACKAGE_LIB_DIR)" -Wl,-rpath,'$$ORIGIN/lib' \
		-Wl,-soname,libghatana_whisper_jni.so -lwhisper -o "$(OUTPUT)"
	@printf 'whisper.cpp.version=%s\nwhisper.cpp.commit=%s\ntarget.triple=%s\nbuild.type=Release\nbuild.shared=true\nggml.native=false\nbridge.cxxflags=-std=c++17 -O2 -fPIC -Wall -Wextra -Werror -shared\ncompiler=%s\ncmake=%s\n' \
		"$(WHISPER_CPP_VERSION)" "$(WHISPER_CPP_COMMIT)" "$(WHISPER_CPP_TARGET_TRIPLE)" \
		"$$($(CXX) --version | head -n 1)" "$$($(CMAKE) --version | head -n 1)" \
		> "$(OUTPUT_DIR)/build-info.properties"
	@set -eu; find "$(PACKAGE_LIB_DIR)" -maxdepth 1 -type f -name '*.so*' -print | sort | while IFS= read -r library; do \
		name="$${library##*/}"; digest="$$(sha256sum "$$library" | cut -d ' ' -f 1)"; \
		printf 'runtime.%s.sha256=%s\n' "$$name" "$$digest"; \
	done >> "$(OUTPUT_DIR)/build-info.properties"
	@printf 'jni.sha256=%s\n' "$$(sha256sum "$(OUTPUT)" | cut -d ' ' -f 1)" >> "$(OUTPUT_DIR)/build-info.properties"
	@(cd "$(OUTPUT_DIR)" && sha256sum libghatana_whisper_jni.so) > "$(OUTPUT_DIR)/package.sha256"

abi: $(OUTPUT)
	@set -eu; symbols="$$(nm -D --defined-only "$(OUTPUT)")"; \
	for symbol in \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1init_1from_1file \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1free \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1new_1cancellation \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1cancel \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1free_1cancellation \
	  Java_com_ghatana_media_stt_engine_native_1whisper_WhisperCppAdapter_whisper_1full; do \
	  printf '%s\n' "$$symbols" | grep -F "$$symbol" >/dev/null || { echo "Missing JNI export: $$symbol" >&2; exit 1; }; \
	done; \
	readelf -d "$(OUTPUT)" | grep -F 'libwhisper.so.1' >/dev/null || { echo "Bridge does not link the pinned whisper.cpp ABI" >&2; exit 1; }; \
	readelf -d "$(OUTPUT)" | grep -F 'Library runpath: [$$ORIGIN/lib]' >/dev/null || { echo "Bridge RUNPATH is not relocatable" >&2; exit 1; }; \
	(cd "$(OUTPUT_DIR)" && sha256sum -c package.sha256 >/dev/null && cd lib && sha256sum -c ../runtime.sha256 >/dev/null) || { echo "Packaged native files do not match their build digests" >&2; exit 1; }; \
	relocated="$$(mktemp -d)"; trap 'rm -rf "$$relocated"' EXIT; \
	cp -a "$(OUTPUT_DIR)" "$$relocated/package"; \
	bridge_deps="$$(env -u LD_LIBRARY_PATH ldd "$$relocated/package/libghatana_whisper_jni.so")"; \
	if printf '%s\n' "$$bridge_deps" | grep -F 'not found' >/dev/null; then echo "Unresolved packaged bridge dependency" >&2; exit 1; fi; \
	printf '%s\n' "$$bridge_deps" | grep -F "libwhisper.so.1 => $$relocated/package/lib/" >/dev/null || { echo "Relocated bridge did not resolve bundled libwhisper" >&2; exit 1; }; \
	whisper_deps="$$(env -u LD_LIBRARY_PATH ldd "$$relocated/package/lib/libwhisper.so")"; \
	if printf '%s\n' "$$whisper_deps" | grep -F 'not found' >/dev/null; then echo "Unresolved packaged whisper dependency" >&2; exit 1; fi; \
	if printf '%s\n' "$$whisper_deps" | grep -E 'libggml[^ ]* => ' | grep -vF "=> $$relocated/package/lib/" >/dev/null; then echo "Relocated whisper resolved ggml outside its package" >&2; exit 1; fi; \
	echo "Whisper JNI exports, pinned ABI, relocatable RUNPATH, and runtime dependencies verified"

clean:
	rm -rf "$(OUTPUT_DIR)"
