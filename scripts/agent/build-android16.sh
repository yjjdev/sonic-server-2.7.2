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
git -C agent apply "$script_dir/android16.patch"
sed 's/<version>SONIC_VERSION<\//<version>2.7.2<\//' agent/pom.xml > pom.xml
mv -- pom.xml agent/pom.xml
mvn --batch-mode --file agent/pom.xml package "-Dplatform=$platform" -Dmaven.test.skip=true

mkdir -p -- "$output_dir/plugins"
cp -- "$scrcpy_file" "$output_dir/plugins/"
cp -- "agent/target/sonic-agent-$platform.jar" "$output_dir/"
printf 'Agent JAR 和 scrcpy 插件已写入 %s\n' "$output_dir"
