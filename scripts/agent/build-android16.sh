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
agent_commit=acae68d4abe2a5cf22db732368912446f2172a9e
installed_agent_dir=${SONIC_AGENT_DIR:-}
source_archive=${SONIC_AGENT_SOURCE_ARCHIVE:-}
if [[ -z "$source_archive" && -n "$installed_agent_dir" ]]; then
    bundled_source="$(dirname -- "$installed_agent_dir")/sonic-agent-upstream-${agent_commit:0:8}.tar.gz"
    if [[ -f "$bundled_source" ]]; then
        source_archive="$bundled_source"
    fi
fi
if [[ -n "$source_archive" ]]; then
    source_archive_dir=$(cd -- "$(dirname -- "$source_archive")" && pwd -P)
    source_archive="$source_archive_dir/$(basename -- "$source_archive")"
fi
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
agent_archive_sha256=e11b9b5f044aa0552079ba2eb87fc61844090b4bb3c12b40ce0145ae354471db
download=(curl --fail --progress-bar --show-error --location --connect-timeout 15 --max-time 90 --retry 2)

verify_sha256() {
    if command -v sha256sum >/dev/null; then
        printf '%s  %s\n' "$1" "$2" | sha256sum -c -
    else
        printf '%s  %s\n' "$1" "$2" | shasum -a 256 -c -
    fi
}

if [[ -n "$source_archive" ]]; then
    verify_sha256 "$agent_archive_sha256" "$source_archive"
fi

if [[ -n "${SONIC_SCRCPY_SERVER:-}" ]]; then
    printf '正在使用指定的本地 scrcpy %s。\n' "$scrcpy_version"
    cp -- "$SONIC_SCRCPY_SERVER" "$work_dir/$scrcpy_file"
elif [[ -n "$installed_agent_dir" && -f "$installed_agent_dir/plugins/$scrcpy_file" ]] &&
    verify_sha256 "$scrcpy_sha256" "$installed_agent_dir/plugins/$scrcpy_file" >/dev/null 2>&1; then
    printf '正在复用已有的 scrcpy %s。\n' "$scrcpy_version"
    cp -- "$installed_agent_dir/plugins/$scrcpy_file" "$work_dir/$scrcpy_file"
else
    printf '正在下载 scrcpy %s。\n' "$scrcpy_version"
    "${download[@]}" \
        "https://github.com/Genymobile/scrcpy/releases/download/v$scrcpy_version/$scrcpy_file" \
        --output "$work_dir/$scrcpy_file"
fi
cd -- "$work_dir"
verify_sha256 "$scrcpy_sha256" "$scrcpy_file"

mkdir agent
if [[ -n "$source_archive" ]]; then
    printf '正在解压已校验的 Agent 源码。\n'
    tar -xzf "$source_archive" --strip-components=1 -C agent
else
    printf '正在下载 Agent 源码 %s。\n' "$agent_commit"
    if "${download[@]}" "https://codeload.github.com/SonicCloudOrg/sonic-agent/tar.gz/$agent_commit" \
        --output agent.tar.gz; then
        tar -xzf agent.tar.gz --strip-components=1 -C agent
    else
        printf '源码归档下载失败，改用 Git 获取同一提交。\n' >&2
        git -C agent init --quiet
        git -C agent -c http.lowSpeedLimit=1 -c http.lowSpeedTime=30 fetch --depth=1 \
            https://github.com/SonicCloudOrg/sonic-agent.git "$agent_commit"
        git -C agent -c core.autocrlf=false checkout --quiet --detach "$agent_commit"
    fi
fi
android_websocket=agent/src/main/java/org/cloud/sonic/agent/websockets/AndroidWSServer.java
tr -d '\r' < "$android_websocket" > android-websocket.java
mv -- android-websocket.java "$android_websocket"
git -C agent apply "$script_dir/android16.patch"
sed 's/<version>SONIC_VERSION<\//<version>2.7.2<\//' agent/pom.xml > pom.xml
mv -- pom.xml agent/pom.xml

printf '正在编译 Android 应用信息采集器。\n'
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
    printf '正在用 Docker Maven 构建 Agent。\n'
    MSYS2_ARG_CONV_EXCL='*' docker run --rm \
        --mount "type=bind,source=$docker_work_dir,target=/workspace" \
        --mount type=volume,source=sonic-maven-cache,target=/root/.m2 \
        --workdir /workspace \
        maven:3-eclipse-temurin-17 mvn "${maven_args[@]}"
else
    printf '正在用本机 Maven 构建 Agent。\n'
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
