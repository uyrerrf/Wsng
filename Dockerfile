# syntax=docker/dockerfile:1
#
# Viewer image. Two stages, ~6 MB final: the viewer has no dependencies at all,
# so a distroless static image is the honest target rather than a stretch goal.
#
# Built from the repository root so `viewer/` is the only thing copied in:
#     docker build -t nexus-viewer .

FROM golang:1.22-alpine AS build
WORKDIR /src
ENV CGO_ENABLED=0 GOFLAGS=-trimpath
COPY viewer/go.mod ./
RUN go mod download
COPY viewer/ ./
RUN go build -ldflags="-s -w" -o /out/nexus-viewer .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/nexus-viewer /usr/local/bin/nexus-viewer
# Render (and Fly, Cloud Run, …) inject PORT; the binary honours it and then
# insists on a token before it will listen on anything but loopback.
ENV PORT=8777
EXPOSE 8777
USER nonroot:nonroot
ENTRYPOINT ["/usr/local/bin/nexus-viewer"]
