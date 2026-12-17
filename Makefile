# Convenience targets. Everything here is also runnable by hand; see DEPLOY.md.
#
#   make apk          Gradle release build (what CI does)
#   make apk-fast     aapt2/javac/d8 direct build, no Gradle, ~4s
#   make viewer       operator viewer for this host
#   make dist         both binaries + APK into dist/
#   make test         every test in the project
#   make docker       build both images

SHELL := /bin/bash
VERSION ?= 3.0.0
GOOS    ?= $(shell go env GOOS)
GOARCH  ?= $(shell go env GOARCH)

.PHONY: apk apk-fast viewer relay test test-perm test-viewer test-relay dist docker clean fmt

apk:
	./gradlew :payload:assembleRelease --no-daemon \
		-PappVersionName=$(VERSION) -PappVersionCode=$(shell date +%s)

apk-fast:
	ANDROID_SDK_ROOT=$${ANDROID_SDK_ROOT:-/usr/lib/android-sdk} \
	VERSION_NAME=$(VERSION) bash tools/build_apk.sh

viewer:
	cd viewer && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o ../build/nexus-viewer .

relay:
	cd relay && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o ../build/nexus-relay .

test: test-perm test-viewer test-relay

test-perm:
	mkdir -p build/test && javac -d build/test \
		payload/src/com/zaka/nexus/util/PermText.java tests/PermTextTest.java && \
		java -cp build/test PermTextTest

test-viewer:
	cd viewer && go vet ./... && go test ./... -count=1 -timeout 180s

test-relay:
	cd relay && go vet ./... && go test ./... -count=1 -timeout 120s

dist: apk viewer relay
	mkdir -p dist
	cp payload/build/outputs/apk/release/*.apk dist/nexus-payload.apk
	cp build/nexus-viewer dist/nexus-viewer-$(GOOS)-$(GOARCH)
	cp build/nexus-relay dist/nexus-relay-$(GOOS)-$(GOARCH)
	cd dist && sha256sum nexus-* > SHA256SUMS

docker:
	docker build -t nexus-viewer:local .
	docker build -f Dockerfile.relay -t nexus-relay:local .

fmt:
	gofmt -l -w viewer relay

clean:
	rm -rf build dist payload/build .gradle
