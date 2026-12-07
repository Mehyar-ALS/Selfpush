# The Rust server image. Build from the rust/ folder:
#   podman build --format docker --platform linux/amd64,linux/arm64 -f rust/Dockerfile rust/
# The build stage runs natively and cross-compiles with zig; the image is the
# same as the Go one apart from the binary.
FROM --platform=$BUILDPLATFORM docker.io/library/rust:1-alpine3.24@sha256:1516edc7c08f794dd10cb88f2d23e07d1b95867cd381c1c2178030918166d391 AS build
RUN apk add --no-cache cargo-zigbuild zig musl-dev
ARG TARGETARCH
RUN case "$TARGETARCH" in \
      amd64) echo x86_64-unknown-linux-musl ;; \
      arm64) echo aarch64-unknown-linux-musl ;; \
      *) echo "unsupported architecture $TARGETARCH" >&2; exit 1 ;; \
    esac > /target && rustup target add "$(cat /target)"
WORKDIR /src
COPY selfpush-server/ ./selfpush-server/
ARG VERSION=dev
ENV SELFPUSH_VERSION=$VERSION
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    cd selfpush-server \
    && cargo zigbuild --release --locked --bin selfpush-rs --target "$(cat /target)" \
    && mkdir /out && cp "target/$(cat /target)/release/selfpush-rs" /out/app

FROM alpine:3.24.4@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf
RUN addgroup -g 10001 app && adduser -D -H -u 10001 -G app app \
    && mkdir -p /data/attachments && chown -R app:app /data
COPY --from=build /out/app /usr/local/bin/app
ENV APP_LISTEN_ADDR=:8080 APP_DATA_DIR=/data APP_LOGIN_MODE=local
USER 10001:10001
EXPOSE 8080
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD ["app", "healthcheck"]
ENTRYPOINT ["app"]
