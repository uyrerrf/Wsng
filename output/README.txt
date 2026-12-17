Prebuilt artefacts (v3.0.0)
===========================

nexus-payload.apk               release APK, signed v2+v3, com.zaka.nexus 3.0.0
                                (minSdk 24 / targetSdk 34 / compileSdk 35)

nexus-viewer-linux-amd64        operator console, static Go binary
                                ./nexus-viewer-linux-amd64 -endpoint <ip:port> -token <p2p token> -auth <console token>
                                ./nexus-viewer-linux-amd64 -relay wss://host/ws/viewer -auth <relay password>

Rebuild everything from source with:

    ./gradlew :payload:assembleRelease
    cd viewer && go build -o ../build/nexus-viewer .
    cd relay  && go build -o ../build/nexus-relay .

Full instructions: DEPLOY.md.  What changed in 3.0: IMPROVEMENTS.md.
