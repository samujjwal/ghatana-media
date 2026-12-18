#!/usr/bin/env bash
# Build a pinned, unprivileged OCI test recorder from verified local inputs.
set -euo pipefail

if [[ $# != 5 ]]; then
  echo "Usage: $0 FFMPEG_TAR X264_TAR ZIMG_DEB BASE_IMAGE_ID OUTPUT_TAG" >&2
  exit 2
fi
ffmpeg_tar=$(realpath "$1")
x264_tar=$(realpath "$2")
zimg_deb=$(realpath "$3")
base=$4
tag=$5
jobs=${J16_BUILD_JOBS:-1}
[[ $jobs =~ ^[1-8]$ ]] || { echo 'J16_BUILD_JOBS must be an integer from 1 through 8' >&2; exit 2; }
[[ $(uname -s) == Linux && $(uname -m) == x86_64 ]]
[[ $base =~ ^sha256:[0-9a-f]{64}$ && $tag =~ ^media-j16-recorder:[a-zA-Z0-9_.-]+$ ]]
for command in sha256sum gcc g++ make pkg-config dpkg-deb tar docker readelf findmnt; do
  command -v "$command" >/dev/null
done
printf '%s  %s\n' \
  7138d28c96d9d3e3af4ee3d8cad72741f8ffb40da90c1112235dea3ecd3178a3 "$ffmpeg_tar" \
  4672fb415c34bf16e2ed9cd43d1ab865158f586c7f1406d507f7f44516fb5ec8 "$x264_tar" \
  bc8fa002e0ae1da0bd080679848e0241516d67a425a4695c2be9870d1aef3e1d "$zimg_deb" \
  ea721fe100082db930078ad02e2e5e76825a05b71206f32c70cc3c00fee75c80 "$(gcc -print-file-name=libz.a)" \
  9e5b96d63773a5d177ba264254390f792be07e41748ebd94730981c6cac31cc6 /usr/share/doc/zlib1g/copyright | sha256sum --check --status
[[ $(docker image inspect "$base" --format '{{.Id}}') == "$base" ]]
[[ $(docker image inspect "$base" --format '{{len .RepoTags}}') -gt 0 ]] || {
  echo 'The base image must retain an existing tag' >&2; exit 1;
}
if docker image inspect "$tag" >/dev/null 2>&1; then
  echo "Output tag already exists: $tag" >&2
  exit 1
fi
scratch_parent=${TMPDIR:-/tmp}
df -h "$HOME" "$scratch_parent"
findmnt -T "$scratch_parent"
available_kib=$(df -Pk "$scratch_parent" | awk 'END {print $4}')
# Allow 2 GiB for the build while retaining 10 GiB free.
(( available_kib >= 12 * 1024 * 1024 )) || { echo 'Insufficient scratch space' >&2; exit 1; }
docker system df
scratch=$(mktemp -d "$scratch_parent/media-j16-recorder.XXXXXXXX")
alias="media-j16-base:$(basename "$scratch" | tr '[:upper:]' '[:lower:]' | tr '.' '-')"
alias_owned=false
cleanup() {
  if [[ $alias_owned == true ]]; then docker image rm "$alias" >/dev/null 2>&1 || true; fi
  rm -rf -- "$scratch"
}
trap cleanup EXIT
mkdir -p "$scratch"/{ffmpeg,x264,zimg,prefix/lib/pkgconfig,context}
tar -xJf "$ffmpeg_tar" -C "$scratch/ffmpeg" --strip-components=1
tar -xzf "$x264_tar" -C "$scratch/x264" --strip-components=1
dpkg-deb -x "$zimg_deb" "$scratch/zimg"
(
  cd "$scratch/x264"
  ./configure --prefix="$scratch/prefix" --enable-static --disable-cli --disable-asm --disable-opencl
  nice -n 15 make -j"$jobs"
  nice -n 15 make install
)
cat > "$scratch/prefix/lib/pkgconfig/zimg.pc" <<EOF
prefix=$scratch/zimg/usr
libdir=\${prefix}/lib/x86_64-linux-gnu
includedir=\${prefix}/include
Name: zimg
Description: zimg
Version: 3.0.6
Libs: -L\${libdir} -lzimg
Libs.private: -lstdc++ -lm -lpthread
Cflags: -I\${includedir}
EOF
(
  export PKG_CONFIG_PATH="$scratch/prefix/lib/pkgconfig"
  cd "$scratch/ffmpeg"
  nice -n 15 ./configure --prefix="$scratch/recorder" --disable-autodetect --disable-x86asm \
    --disable-doc --disable-debug --disable-network --disable-devices --disable-avdevice \
    --disable-shared --enable-static --enable-gpl --enable-libx264 --enable-libzimg --enable-zlib --pkg-config-flags=--static \
    --extra-cflags=-fno-pie --extra-ldflags='-static -no-pie' --disable-everything \
    --enable-ffmpeg --enable-ffprobe --enable-avcodec --enable-avformat --enable-avfilter --enable-avutil \
    --enable-swresample --enable-swscale --enable-protocol='file,pipe' --enable-demuxer='mov,wav,webvtt,concat,image2,rawvideo' \
    --enable-muxer='mov,mp4,hash,pcm_s16le,webvtt,wav,image2,rawvideo' \
    --enable-decoder='h264,mpeg4,rawvideo,aac,alac,pcm_s16le,pcm_s24le,movtext,webvtt,png' \
    --enable-encoder='libx264,aac,alac,pcm_s16le,movtext,webvtt,rawvideo,png,mpeg4' --enable-parser='h264,mpeg4video,aac' \
    --enable-filter='anull,aresample,aformat,format,null,scale,zscale,atrim,asetpts,atempo,concat,buffer,buffersink,abuffer,abuffersink,metadata,select,settb,overlay,crop' \
    --enable-bsf='h264_mp4toannexb,aac_adtstoasc'
  nice -n 15 make -j"$jobs"
  for binary in ffmpeg ffprobe; do
    readelf -l "$binary" > "$scratch/$binary.headers"
    if grep -Eq 'INTERP|DYNAMIC' "$scratch/$binary.headers"; then
      echo "$binary is not self-contained" >&2
      exit 1
    fi
  done
  ./ffmpeg -hide_banner -encoders > "$scratch/encoders"
  ./ffmpeg -hide_banner -filters > "$scratch/filters"
  ./ffmpeg -hide_banner -muxers > "$scratch/muxers"
  ./ffmpeg -hide_banner -demuxers > "$scratch/demuxers"
  ./ffmpeg -hide_banner -decoders > "$scratch/decoders"
  for encoder in libx264 aac mov_text png mpeg4 rawvideo alac webvtt; do grep -Eq "[[:space:]]$encoder[[:space:]]" "$scratch/encoders"; done
  for filter in zscale atempo metadata select settb scale format overlay crop; do grep -Eq "[[:space:]]$filter[[:space:]]" "$scratch/filters"; done
  for muxer in mp4 wav image2 rawvideo; do grep -Eq "[[:space:]]$muxer[[:space:]]" "$scratch/muxers"; done
  for demuxer in mov concat image2 rawvideo; do grep -Eq "[[:space:]]$demuxer(,|[[:space:]])" "$scratch/demuxers"; done
  for decoder in h264 png; do grep -Eq "[[:space:]]$decoder[[:space:]]" "$scratch/decoders"; done
  cp ffmpeg ffprobe "$scratch/context/"
  cp COPYING.GPLv2 "$scratch/context/FFMPEG-LICENSE.txt"
)
cp "$scratch/x264/COPYING" "$scratch/context/X264-LICENSE.txt"
cp "$scratch/zimg/usr/share/doc/libzimg-dev/copyright" "$scratch/context/ZIMG-LICENSE.txt"
cp /usr/share/doc/zlib1g/copyright "$scratch/context/ZLIB-LICENSE.txt"
if docker image inspect "$alias" >/dev/null 2>&1; then echo 'Temporary alias already exists' >&2; exit 1; fi
docker image tag "$base" "$alias"
alias_owned=true
cat > "$scratch/context/Dockerfile" <<EOF
FROM $alias
COPY --chown=0:0 --chmod=0555 ffmpeg ffprobe /opt/media-recorder/
COPY --chown=0:0 *-LICENSE.txt /opt/media-recorder/licenses/
EOF
docker build --network=none --pull=false --tag "$tag" "$scratch/context"
sha256sum "$scratch/context/ffmpeg" "$scratch/context/ffprobe"
docker image inspect "$tag" --format '{{.Id}}'
