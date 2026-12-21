#!/bin/sh
# 在连接测试机的 Sonic Agent 上执行：sh fastbot-release.sh <设备序列号>
set -eu

if [ "$#" -ne 1 ] || [ -z "$1" ]; then
    printf '%s\n' '用法：sh fastbot-release.sh <ADB 设备序列号> （可用 ADB 指定 Agent 的 adb 路径）' >&2
    exit 2
fi
serial=$1
adb_command=${ADB:-adb}
if [ "$("$adb_command" -s "$serial" get-state 2>/dev/null)" != device ]; then
    printf '设备 %s 未在当前 ADB 中在线。\n' "$serial" >&2
    exit 1
fi

"$adb_command" -s "$serial" shell sh <<'ANDROID'
root=/sdcard/sonic-fastbot

proc_started_at() (
    IFS= read -r record < "/proc/$1/stat" || exit 1
    set -- ${record##*) }
    [ "$1" != Z ] && [ -n "${20}" ] && printf '%s\n' "${20}"
) 2>/dev/null

read_identity() (
    read -r pid started < "$1" || exit 1
    case "$pid:$started" in *[!0-9:]*|:*|*:) exit 1 ;; esac
    [ "$pid" -gt 1 ] && [ "$(proc_started_at "$pid")" = "$started" ] && printf '%s %s\n' "$pid" "$started"
) 2>/dev/null

stop_pid() (
    pid=$1
    started=$2
    [ "$(proc_started_at "$pid")" = "$started" ] || exit 0
    kill -TERM "$pid" 2>/dev/null || :
    for poll in 1 2 3; do
        [ "$(proc_started_at "$pid")" = "$started" ] || exit 0
        sleep 1
    done
    [ "$(proc_started_at "$pid")" = "$started" ] || exit 0
    kill -KILL "$pid" 2>/dev/null || :
    sleep 1
    [ "$(proc_started_at "$pid")" != "$started" ]
)

# 已部署新版的轮次先写停止标记，防止 worker 正在启动或重新打开 App。
for identity in "$root"/*/*/worker.identity "$root"/*/*/monkey.pid; do
    if [ -f "$identity" ] && read_identity "$identity" >/dev/null; then
        touch "${identity%/*}/stop-requested" || exit 1
    fi
done
for identity in "$root"/*/*/monkey.pid; do
    if [ -f "$identity" ] && process=$(read_identity "$identity"); then
        stop_pid "${process%% *}" "${process#* }" || { echo "无法停止 Fastbot：${identity%/*}"; exit 1; }
    fi
done

# 旧版未记录 PID。只识别使用 Fastbot JAR 或本项目输出目录的 Monkey。
legacy_monkey_ids() {
    if command -v pidof >/dev/null 2>&1; then
        pidof com.android.commands.monkey
    else
        ps | while read -r user pid fields; do
            [ "${fields##* }" = com.android.commands.monkey ] && printf '%s\n' "$pid"
        done
    fi
}
for pid in $(legacy_monkey_ids); do
    case "$pid" in ''|*[!0-9]*) continue ;; esac
    [ "$pid" -gt 1 ] || continue
    started=$(proc_started_at "$pid") || continue
    if (tr '\000' '\n' < "/proc/$pid/environ" | grep -Eq '^CLASSPATH=(.*:)?/sdcard/monkeyq\.jar(:|$)') 2>/dev/null ||
        (tr '\000' '\n' < "/proc/$pid/cmdline" | grep -q "^$root/.*/fastbot$") 2>/dev/null; then
        stop_pid "$pid" "$started" || { echo "无法停止旧版 Fastbot PID $pid"; exit 1; }
    else
        if [ "$(proc_started_at "$pid")" = "$started" ]; then
            echo "无法确认 Monkey PID $pid 属于 Fastbot，设备上的 UIAutomator2 未被重置。"
            exit 1
        fi
    fi
done

am force-stop io.appium.uiautomator2.server &&
    am force-stop io.appium.uiautomator2.server.test || exit 1
echo 'Fastbot 和设备端 UIAutomator2 已释放。下次运行由 Sonic 重新启动 UIAutomator2。'
ANDROID
