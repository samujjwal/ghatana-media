#!/usr/bin/env bash
set -euo pipefail

# Build a local development image. The compiler and host are trusted deployment inputs.
# The processing worker receives only root-owned, self-contained executables.
if [[ $# != 3 ]]; then
  echo "usage: $0 BASE_IMAGE_SHA256 LOCAL_TAG WORK_DIRECTORY" >&2
  exit 2
fi
base=$1
tag=$2
work=$3
[[ $base =~ ^sha256:[0-9a-f]{64}$ && $tag =~ ^media-dev-recorder-tools:[a-z0-9-]+$ && $work = /* ]] || exit 2
root=$(cd "$(dirname "$0")/.." && pwd)
[[ $work != / && ! -L $work ]] || { echo "work directory must be a private directory" >&2; exit 2; }
if [[ ! -e $work ]]; then mkdir -p -m 700 "$work"; fi
[[ -d $work && -O $work && $(stat -c '%a' "$work") = 700 ]] || {
  echo "work directory must be owned by the caller with mode 0700" >&2
  exit 2
}
if docker image inspect "$tag" >/dev/null 2>&1; then
  echo "local image tag already exists; select a new tag" >&2
  exit 2
fi
source_name=ffmpeg-8.1.3.tar.xz
source_sha=7138d28c96d9d3e3af4ee3d8cad72741f8ffb40da90c1112235dea3ecd3178a3
fingerprint=FCF986EA15E6E293A5644F10B4322F04D67658D8
cd "$work"
for name in "$source_name" "$source_name.asc" ffmpeg-devel.asc; do
  if [[ ! -f $name ]]; then
    curl --fail --silent --show-error --location --output "$name.tmp" "https://ffmpeg.org/$([[ $name = ffmpeg-devel.asc ]] || printf 'releases/')$name"
    mv "$name.tmp" "$name"
  fi
done
printf '%s  %s\n' "$source_sha" "$source_name" | sha256sum --check --status
mkdir -p keyring
chmod 700 keyring
gpg --homedir "$work/keyring" --batch --import ffmpeg-devel.asc >/dev/null 2>&1
gpg --homedir "$work/keyring" --batch --status-fd 1 --verify "$source_name.asc" "$source_name" 2>/dev/null |
  grep -q "^\\[GNUPG:\\] VALIDSIG $fingerprint "
build=$(mktemp -d "$work/build.XXXXXXXX")
trap 'rm -rf -- "$build"' EXIT
tar -xf "$source_name" -C "$build"
cd "$build/ffmpeg-8.1.3"
./configure --prefix=/opt/media-recorder --disable-autodetect --disable-x86asm --disable-doc --disable-debug \
  --disable-network --disable-devices --disable-avdevice --disable-shared --enable-static --enable-zlib \
  --extra-cflags=-fno-pie --extra-ldflags="-static -no-pie" --disable-everything \
  --enable-ffmpeg --enable-ffprobe --enable-avcodec --enable-avformat --enable-avfilter --enable-avutil \
  --enable-swresample --enable-swscale --enable-protocol=file,pipe --enable-demuxer=mov,wav,webvtt,rawvideo,image2 \
  --enable-muxer=mov,mp4,hash,pcm_s16le,webvtt,rawvideo,wav,image2 --enable-decoder=h264,mpeg4,rawvideo,aac,alac,pcm_s16le,pcm_s24le,movtext,webvtt,png \
  --enable-encoder=alac,pcm_s16le,movtext,rawvideo,webvtt,mpeg4,png --enable-parser=h264,mpeg4video,aac \
  --enable-filter=anull,aresample,aformat,format,null,scale,overlay,atempo,metadata,select,settb --enable-bsf=h264_mp4toannexb,aac_adtstoasc >"$work/configure.log" 2>&1
make -j8 ffmpeg ffprobe >"$work/build.log" 2>&1
for binary in ffmpeg ffprobe; do
  if readelf -l "$binary" | grep -Eq 'INTERP|DYNAMIC'; then
    echo "$binary is not statically linked" >&2
    exit 1
  fi
done
# Check the actual compiled capabilities used by J16 and project frame extraction.
./ffmpeg -hide_banner -filters >"$build/filters.log" 2>&1
./ffmpeg -hide_banner -muxers >"$build/muxers.log" 2>&1
./ffmpeg -hide_banner -encoders >"$build/encoders.log" 2>&1
./ffmpeg -hide_banner -demuxers >"$build/demuxers.log" 2>&1
./ffmpeg -hide_banner -decoders >"$build/decoders.log" 2>&1
for filter in atempo metadata select settb scale format; do
  grep -Eq "[[:space:]]$filter[[:space:]]" "$build/filters.log" || {
    echo "compiled ffmpeg lacks the required $filter filter" >&2; exit 1;
  }
done
for muxer in wav image2; do
  grep -Eq "[[:space:]]$muxer[[:space:]]" "$build/muxers.log" || {
    echo "compiled ffmpeg lacks the required $muxer muxer" >&2; exit 1;
  }
done
for encoder in pcm_s16le png; do
  grep -Eq "[[:space:]]$encoder[[:space:]]" "$build/encoders.log" || {
    echo "compiled ffmpeg lacks the required $encoder encoder" >&2; exit 1;
  }
done
grep -Eq '[[:space:]]mov(,|[[:space:]])' "$build/demuxers.log" && \
  grep -Eq '[[:space:]]h264[[:space:]]' "$build/decoders.log" || {
  echo 'compiled ffmpeg lacks the required MOV demuxer or H.264 decoder' >&2; exit 1;
}
context="$work/image-context"
mkdir -p "$context"
cp ffmpeg ffprobe "$work/$source_name" "$context/"
{
  printf 'FFmpeg 8.1.3\nSource SHA-256: %s\nSigning key: %s\n' "$source_sha" "$fingerprint"
  sha256sum ffmpeg ffprobe
  cc --version | head -n 1
} >"$context/SOURCE.txt"
# BuildKit resolves local images by tag. Bind that tag to the requested image ID.
base_tag="media-dev-recorder-base:${base#sha256:}"
existing=$(docker image inspect --format '{{.Id}}' "$base_tag" 2>/dev/null || true)
if [[ -n $existing && $existing != "$base" ]]; then
  echo "local base tag does not match the requested image" >&2
  exit 1
fi
if [[ -z $existing ]]; then docker tag "$base" "$base_tag"; fi
docker build --network none --pull=false --build-arg "MEDIA_BASE_IMAGE=$base_tag" \
  -f "$root/deploy/local-dev/RecorderTools.Dockerfile" -t "$tag" "$context"
docker image inspect --format '{{.Id}}' "$tag"
cat "$context/SOURCE.txt"

[[ $(docker image inspect --format '{{.Id}}' "$base_tag") = "$base" ]] || exit 1
