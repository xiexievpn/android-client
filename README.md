# Xiexie VPN – Android Client

Official open-source Android client for [Xiexie VPN](https://xiexievpn.com).

## Prerequisites (Linux / Ubuntu / Debian)

Install JDK 21, Android SDK (API 35), Android NDK, Go 1.23+, and `curl`, then export environment variables:

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export ANDROID_HOME=~/android-sdk
export NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
```

## Build Steps

Run the following commands from the repository root:

### 1. Download `libv2ray.aar` (`v25.9.5`)

```bash
mkdir -p V2rayNG/app/libs && curl -fSL -o V2rayNG/app/libs/libv2ray.aar \
  https://github.com/2dust/AndroidLibXrayLite/releases/download/v25.9.5/libv2ray.aar
```

### 2. Build Native VPN Cores (`libtun2socks.so`, `libhev-socks5-tunnel.so`, `libhysteria2.so`)

```bash
bash compile-tun2socks.sh && rm -rf libs/riscv64 && cp -r libs/* V2rayNG/app/libs/
bash libhysteria2.sh && cp -r hysteria/libs/* V2rayNG/app/libs/
```

### 3. Build APK

- **Personal install on phone (debug-signed, ready to install):**

```bash
cd V2rayNG && chmod +x gradlew && ./gradlew assemblePlaystoreDebug
```

Output APKs: `V2rayNG/app/build/outputs/apk/playstore/debug/`

- **Release APK** (unsigned unless you set your own keystore env vars `ANDROID_KEYSTORE_FILE`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`, or sign afterwards with `apksigner`):

```bash
cd V2rayNG && chmod +x gradlew && ./gradlew assemblePlaystoreRelease
```

Output APKs: `V2rayNG/app/build/outputs/apk/playstore/release/`
