#!/bin/bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
    printf '用法：bash %s <输出目录>\n' "$0" >&2
    exit 1
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
sdk_dir=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
: "${sdk_dir:?请将 ANDROID_HOME 指向已安装的 Android SDK}"
classpath_separator=:
if [[ $OSTYPE == msys* || $OSTYPE == cygwin* ]]; then
    sdk_dir=$(cygpath -am "$sdk_dir")
    classpath_separator=';'
fi
android_jar="$sdk_dir/platforms/android-34/android.jar"
d8_jar="$sdk_dir/build-tools/34.0.0/lib/d8.jar"
if [[ ! -f $android_jar || ! -f $d8_jar ]]; then
    printf '请在 %s 安装 Android SDK Platform 34 和 Build-Tools 34.0.0。\n' "$sdk_dir" >&2
    exit 1
fi

mkdir -p -- "$1"
output_dir=$(cd -- "$1" && pwd -P)
temp_dir=$(cd -- "${TMPDIR:-/tmp}" && pwd -P)
work_dir=$(mktemp -d "$temp_dir/sonic-fastbot-build.XXXXXXXX")
[[ $(cd -- "$work_dir" && pwd -P) == "$temp_dir"/sonic-fastbot-build.* ]]
trap 'rm -rf -- "$work_dir"' EXIT
cd -- "$work_dir"

curl --fail --silent --show-error --location --retry 2 \
    https://codeload.github.com/bytedance/Fastbot_Android/tar.gz/d057b99115caf0c315d2b3bd6950326f3a51045c \
    --output fastbot.tar.gz
mkdir fastbot
tar -xzf fastbot.tar.gz --strip-components=1 -C fastbot
git -C fastbot apply "$script_dir/android16.patch"

curl --fail --silent --show-error --location --retry 2 \
    https://repo.maven.apache.org/maven2/com/google/code/gson/gson/2.8.9/gson-2.8.9.jar \
    --output gson.jar
framework_jar=fastbot/monkey/libs/framework.jar
find fastbot/monkey/src/main/java -name '*.java' > sources.txt
mkdir classes
if [[ $classpath_separator == ';' ]]; then
    # The JDK expects a Windows classpath, which is already assembled above.
    export MSYS2_ARG_CONV_EXCL='*'
fi
javac --release 8 -encoding UTF-8 \
    -cp "$framework_jar$classpath_separator$android_jar${classpath_separator}gson.jar" \
    -d classes @sources.txt
jar cf monkey-classes.jar -C classes .
java -cp "$d8_jar" com.android.tools.r8.D8 --min-api 22 --lib "$android_jar" \
    --classpath "$framework_jar" --classpath gson.jar --output monkeyq.jar monkey-classes.jar

cp -- monkeyq.jar "$output_dir/"
printf 'Fastbot monkeyq.jar 已写入 %s\n' "$output_dir"
