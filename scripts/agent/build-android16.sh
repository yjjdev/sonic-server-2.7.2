#!/bin/bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    printf '用法：bash %s <Agent 平台> <输出目录>\n' "$0" >&2
    exit 1
fi

platform=$1
case "$platform" in
    macosx-arm64|macosx-x86_64|linux-arm64|linux-x86|linux-x86_64|windows-x86|windows-x86_64) ;;
    *)
        printf '不支持的 Agent 平台：%s\n' "$platform" >&2
        exit 1
        ;;
esac

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
android_sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Library/Android/sdk"}}
android_jar="$android_sdk/platforms/android-34/android.jar"
d8_jar="$android_sdk/build-tools/34.0.0/lib/d8.jar"
if [[ ! -f "$android_jar" || ! -f "$d8_jar" ]]; then
    printf '请安装 Android SDK Platform 34 和 Build-Tools 34.0.0，并设置 ANDROID_HOME。\n' >&2
    exit 1
fi
mkdir -p -- "$2"
output_dir=$(cd -- "$2" && pwd -P)
temp_dir=$(cd -- "${TMPDIR:-/tmp}" && pwd -P)
work_dir=$(mktemp -d "$temp_dir/sonic-agent-build.XXXXXXXX")
[[ $(cd -- "$work_dir" && pwd -P) == "$temp_dir"/sonic-agent-build.* ]]
trap 'rm -rf -- "$work_dir"' EXIT

scrcpy_version=5.1
scrcpy_file="scrcpy-server-v$scrcpy_version"
scrcpy_sha256=7adb82c9634e015df3b34d7eef44a2a0fde4cd2a5d302a886e438e47f15c1739

cd -- "$work_dir"
curl --fail --silent --show-error --location --retry 2 \
    "https://github.com/Genymobile/scrcpy/releases/download/v$scrcpy_version/$scrcpy_file" \
    --output "$scrcpy_file"
if command -v sha256sum >/dev/null; then
    printf '%s  %s\n' "$scrcpy_sha256" "$scrcpy_file" | sha256sum -c -
else
    printf '%s  %s\n' "$scrcpy_sha256" "$scrcpy_file" | shasum -a 256 -c -
fi

curl --fail --silent --show-error --location --retry 2 \
    https://codeload.github.com/SonicCloudOrg/sonic-agent/tar.gz/acae68d4abe2a5cf22db732368912446f2172a9e \
    --output agent.tar.gz
mkdir agent
tar -xzf agent.tar.gz --strip-components=1 -C agent
android_websocket=agent/src/main/java/org/cloud/sonic/agent/websockets/AndroidWSServer.java
tr -d '\r' < "$android_websocket" > android-websocket.java
mv -- android-websocket.java "$android_websocket"
git -C agent apply "$script_dir/android16.patch"
sed 's/<version>SONIC_VERSION<\//<version>2.7.2<\//' agent/pom.xml > pom.xml
mv -- pom.xml agent/pom.xml

mkdir -p app-info-classes agent/src/main/android-resources
javac --release 8 -cp "$android_jar" -d app-info-classes "$script_dir/android/AppInfo.java"
java -cp "$d8_jar" com.android.tools.r8.D8 --release --min-api 28 --lib "$android_jar" \
    --output agent/src/main/android-resources/sonic-app-info.jar app-info-classes/org/cloud/sonic/appinfo/AppInfo.class
maven_args=(--batch-mode --file agent/pom.xml package "-Dplatform=$platform" -Dmaven.test.skip=true)
if [[ ${SONIC_MAVEN_DOCKER:-0} == 1 ]] || ! command -v mvn >/dev/null 2>&1; then
    if ! command -v docker >/dev/null 2>&1; then
        printf '找不到 Docker。请启动 Docker Desktop，或在本机安装 Maven。\n' >&2
        exit 1
    fi
    docker_work_dir=$work_dir
    case "$OSTYPE" in
        msys*|cygwin*) docker_work_dir=$(cygpath -am "$work_dir") ;;
    esac
    MSYS2_ARG_CONV_EXCL='*' docker run --rm \
        --mount "type=bind,source=$docker_work_dir,target=/workspace" \
        --mount type=volume,source=sonic-maven-cache,target=/root/.m2 \
        --workdir /workspace \
        maven:3-eclipse-temurin-17 mvn "${maven_args[@]}"
else
    mvn "${maven_args[@]}"
fi

agent_jar="$work_dir/agent/target/sonic-agent-$platform.jar"
mkdir artifact-check
(
    cd artifact-check
    jar xf "$agent_jar" BOOT-INF/classes/sonic-app-info.jar
    [[ -s BOOT-INF/classes/sonic-app-info.jar ]]
    cmp BOOT-INF/classes/sonic-app-info.jar ../agent/src/main/android-resources/sonic-app-info.jar
)
mkdir -p -- "$output_dir/plugins"
cp -- "$scrcpy_file" "$output_dir/plugins/"
cp -- "$agent_jar" "$output_dir/"
printf 'Agent JAR 和 scrcpy 插件已写入 %s\n' "$output_dir"
