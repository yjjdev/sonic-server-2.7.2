import com.android.ddmlib.IShellOutputReceiver
import org.cloud.sonic.agent.bridge.android.AndroidDeviceBridgeTool
import org.cloud.sonic.agent.common.interfaces.StepType

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

// Sonic 安卓测试用例的唯一一步：运行自定义脚本，语言 Groovy。
def device = androidStepHandler.iDevice
String serial = device?.serialNumber
if (!serial || device.getState()?.name() != 'ONLINE') {
    throw new IllegalStateException('Sonic 当前没有选中在线的 Android 设备')
}
def log = androidStepHandler.log

def runVerified = { String command, String success, String operation ->
    def bytes = new ByteArrayOutputStream()
    def output = [
        addOutput: { byte[] data, int offset, int length -> bytes.write(data, offset, length) },
        flush: { },
        isCancelled: { Thread.currentThread().isInterrupted() }
    ] as IShellOutputReceiver
    device.executeShellCommand(command, output, 25L, TimeUnit.SECONDS)
    String response = new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim()
    if (!response.readLines().contains(success)) {
        throw new IllegalStateException("${operation}失败：${response ?: '设备未返回完成标记'}")
    }
}

// 与 fastbot-release.sh 一样，核对进程身份，既支持有 PID 记录的新轮次，也支持旧轮次。
String stopFastbot = '''
root=/sdcard/sonic-fastbot

proc_started_at() (
    IFS= read -r record < "/proc/$1/stat" || exit 1
    set -- ${record##*) }
    [ "$1" != Z ] && [ -n "${20}" ] && printf '%s\\n' "${20}"
) 2>/dev/null

read_identity() (
    read -r pid started < "$1" || exit 1
    case "$pid:$started" in *[!0-9:]*|:*|*:) exit 1 ;; esac
    [ "$pid" -gt 1 ] && [ "$(proc_started_at "$pid")" = "$started" ] && printf '%s %s\\n' "$pid" "$started"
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
            [ "${fields##* }" = com.android.commands.monkey ] && printf '%s\\n' "$pid"
        done
    fi
}
for pid in $(legacy_monkey_ids); do
    case "$pid" in ''|*[!0-9]*) continue ;; esac
    [ "$pid" -gt 1 ] || continue
    started=$(proc_started_at "$pid") || continue
    if (tr '\\000' '\\n' < "/proc/$pid/environ" | grep -Eq '^CLASSPATH=(.*:)?/sdcard/monkeyq\\.jar(:|$)') 2>/dev/null ||
        (tr '\\000' '\\n' < "/proc/$pid/cmdline" | grep -q "^$root/.*/fastbot$") 2>/dev/null; then
        stop_pid "$pid" "$started" || { echo "无法停止旧版 Fastbot PID $pid"; exit 1; }
    else
        if [ "$(proc_started_at "$pid")" = "$started" ]; then
            echo "无法确认 Monkey PID $pid 属于 Fastbot，设备上的 UIAutomator2 未被重置。"
            exit 1
        fi
    fi
done
echo 'SONIC_FASTBOT_STOPPED'
'''
runVerified(stopFastbot, 'SONIC_FASTBOT_STOPPED', '停止 Fastbot')
log.sendStepLog(StepType.INFO, 'Fastbot 已释放', "设备 ${serial}")

// 该用例已经建立自己的 Driver 会话。重置后恢复会话，供 Sonic 生成报告及清理。
try {
    androidStepHandler.getAndroidDriver()?.closeDriver()
} catch (Exception error) {
    log.sendStepLog(StepType.WARN, '关闭当前 Driver 会话时出现异常', error.class.simpleName)
}

Exception releaseError = null
try {
    runVerified('''
am force-stop io.appium.uiautomator2.server &&
    am force-stop io.appium.uiautomator2.server.test &&
    echo 'SONIC_UIA_STOPPED'
''', 'SONIC_UIA_STOPPED', '释放 UIAutomator2')
} catch (Exception error) {
    releaseError = error
    throw error
} finally {
    try {
        def connectedDevice = AndroidDeviceBridgeTool.getIDeviceByUdId(serial) ?: device
        if (connectedDevice.getState()?.name() != 'ONLINE') {
            throw new IllegalStateException("设备 ${serial} 已从 ADB 断开")
        }
        int port = AndroidDeviceBridgeTool.startUiaServer(connectedDevice)
        if (port <= 0) {
            throw new IllegalStateException("无法取得设备 ${serial} 的 UIAutomator2 端口")
        }
        androidStepHandler.startAndroidDriver(connectedDevice, port)
    } catch (Exception error) {
        if (releaseError == null) {
            throw error
        }
        releaseError.addSuppressed(error)
        log.sendStepLog(StepType.WARN, '恢复 Sonic Driver 失败', error.class.simpleName)
    }
}
log.sendStepLog(StepType.INFO, 'Fastbot 清理完成，Sonic Driver 已恢复', serial)
