# Build context: repository root (.)
FROM golang:1.23-alpine AS builder
WORKDIR /src

COPY signaling-server/go.mod ./
COPY signaling-server/*.go ./
RUN go mod tidy && CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/signaling .

FROM scratch
COPY --from=builder /out/signaling /signaling
COPY app/src/main/assets/web /web

ENV PORT=8787 \
    BIND_ADDR=0.0.0.0 \
    STATIC_DIR=/web \
    GOMEMLIMIT=24MiB

EXPOSE 8787
ENTRYPOINT ["/signaling"]
