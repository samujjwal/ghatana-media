FROM eclipse-temurin:27.0.1.1_4-jre-alpine-3.24

# Pin the local development codec package and keep it in the same runtime image
# as the installed Media launcher used by J07/J12/J13/J17.
RUN apk add --no-cache ffmpeg=8.1.4-r0 socat=1.8.1.3-r0

COPY deploy/local-dev/media-dev-entrypoint.sh /usr/local/bin/media-dev-entrypoint
RUN chmod 0555 /usr/local/bin/media-dev-entrypoint
