# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM golang:1.27.4-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY cmd/ ./cmd/
COPY internal/ ./internal/
ARG TARGETOS
ARG TARGETARCH
ARG VERSION=dev
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
    go build -trimpath -ldflags="-s -w -X main.version=$VERSION" -o /out/app ./cmd/server

FROM alpine:3.23
RUN addgroup -g 10001 app && adduser -D -H -u 10001 -G app app \
    && mkdir -p /data/attachments && chown -R app:app /data
COPY --from=build /out/app /usr/local/bin/app
ENV APP_LISTEN_ADDR=:8080 APP_DATA_DIR=/data APP_LOGIN_MODE=disabled
USER 10001:10001
EXPOSE 8080
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD ["app", "healthcheck"]
ENTRYPOINT ["app"]
