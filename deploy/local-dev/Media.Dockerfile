FROM eclipse-temurin:27.0.1.1_4-jre-alpine-3.24

# Pin the local development codec package and keep it in the same runtime image
# as the installed Media launcher used by J07/J12/J13/J17.
RUN apk add --no-cache ffmpeg=8.1.4-r0 socat=1.8.1.3-r0

# File bind mounts need their in-container target paths to exist before Compose
# starts the runtime. Only the exact publisher/license evidence files named by
# the DEV catalog are mounted read-only.
RUN mkdir -p \
      /run/media/license-evidence/examples/media-reference-pack/j07-licensed-kenney-v1/sources \
      /run/media/license-evidence/examples/media-reference-pack/j17-licensed-kenney-v1/sources \
      /run/media/license-evidence/examples/media-reference-pack/j18-licensed-v1/prepared \
      /run/media/license-evidence/test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448 \
      /run/media/license-evidence/test-fixtures/journeys/J-19/calibration-big-buck-bunny-360p-04801-04848 \
      /run/media/license-evidence/test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration && \
    touch \
      /run/media/license-evidence/examples/media-reference-pack/j07-licensed-kenney-v1/sources/kenney-music-jingles-LICENSE.txt \
      /run/media/license-evidence/examples/media-reference-pack/j17-licensed-kenney-v1/sources/kenney-impact-sounds-LICENSE.txt \
      /run/media/license-evidence/examples/media-reference-pack/j17-licensed-kenney-v1/sources/kenney-digital-audio-LICENSE.txt \
      /run/media/license-evidence/examples/media-reference-pack/j18-licensed-v1/prepared/ATTRIBUTION.txt \
      /run/media/license-evidence/test-fixtures/journeys/J-19/big-buck-bunny-360p-02401-02448/ATTRIBUTION.txt \
      /run/media/license-evidence/test-fixtures/journeys/J-19/calibration-big-buck-bunny-360p-04801-04848/ATTRIBUTION.txt \
      /run/media/license-evidence/test-fixtures/journeys/J-08/big-buck-bunny-360p-02401-02448-restoration/ATTRIBUTION.txt

COPY deploy/local-dev/media-dev-entrypoint.sh /usr/local/bin/media-dev-entrypoint
RUN chmod 0555 /usr/local/bin/media-dev-entrypoint
