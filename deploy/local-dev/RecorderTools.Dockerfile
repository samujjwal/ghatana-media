ARG MEDIA_BASE_IMAGE
FROM ${MEDIA_BASE_IMAGE}

# The deployment build installs the verified binaries. Processing workers cannot modify them.
COPY --chown=0:0 --chmod=0555 ffmpeg ffprobe /opt/media-recorder/
COPY --chown=0:0 --chmod=0444 ffmpeg-8.1.3.tar.xz SOURCE.txt /opt/media-recorder/
