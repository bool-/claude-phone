FROM golang:1.26-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY . .
RUN go mod tidy && CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o /out/bridge .

FROM alpine:3.20
RUN apk add --no-cache ca-certificates tzdata && adduser -D -u 10001 bridge && mkdir /data && chown bridge /data
USER bridge
COPY --from=build /out/bridge /usr/local/bin/bridge
VOLUME ["/data"]
ENTRYPOINT ["/usr/local/bin/bridge"]
