import com.android.ddmlib.IShellOutputReceiver
import groovy.transform.Field
import org.cloud.sonic.agent.bridge.android.AndroidDeviceBridgeTool
import org.cloud.sonic.agent.common.interfaces.StepType

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

// 目标设备上 fastbot-init.groovy 执行成功后，直接运行此正式测试步骤。
File agentMonkeyJar = new File('/Users/luozi/Sonic/Fastbot_Android/monkeyq.jar') // 与初始化脚本的 fastbotDir 对应。
String packageName = androidStepHandler.globalParams?.getString('AndroidTestApk')?.trim()
String scenario = 'baseline' // 可填账号、安装状态或测试网络，便于对比。
String profile = 'both' // both 依次跑 explore 和 stress。也可以指定其中一个。
int minutes = 60 // 总测试时长。both 模式将其中一部分分给 stress。
int stressMinutes = 10 // both 模式下的压力时长，其余时间用于 explore。
Integer throttleOverrideMs = null // 留空使用 explore 600 ms、stress 350 ms。
long seed = System.currentTimeMillis() // both 模式下第二轮使用下一个种子。单轮复跑可填报告中的 seed。
boolean bugreport = true
boolean performanceSnapshots = true // 套件的 Sonic 性能监控负责连续采样，这里另存运行前后的诊断快照。
boolean requireXPathActions = false // 使用引路配置时设为 true，并预先推送 /sdcard/max.xpath.actions。
int stuckPageSeconds = 120 // 页面连续无明显变化时尝试退出，设为 0 关闭。
String exploreEntryUri = '' // 可填测试包支持的深链，留空从默认入口探索。
String stressEntryUri = '' // 可单独填写压力轮的入口，不填则沿用默认入口。

@Field static final int ADB_PREFLIGHT_WAIT_SECONDS = 90
@Field static final int ADB_HEARTBEAT_GRACE_SECONDS = 120
@Field static final int ADB_LOG_RECONNECT_SECONDS = 180
@Field static final int ADB_DRIVER_RESTORE_SECONDS = 60
@Field static final int APP_START_TIMEOUT_SECONDS = 30
@Field static final int APP_START_ATTEMPTS = 3
@Field static final int APP_READY_CHECKS = 30
@Field static final int APP_OUTSIDE_SAMPLES = 5
@Field static final int APP_RECOVERY_ATTEMPTS = 8

// ddmlib 的回调按字节分块。收到完整行才解码和判定，避免跨块漏报。
class FastbotLineReceiver implements IShellOutputReceiver {
    private final ByteArrayOutputStream line = new ByteArrayOutputStream()
    private final Closure onLine
    private static final int MAX_LINE_BYTES = 64 * 1024

    FastbotLineReceiver(Closure onLine) {
        this.onLine = onLine
    }

    @Override
    void addOutput(byte[] data, int offset, int length) {
        int end = offset + length
        for (int i = offset; i < end; i++) {
            if (data[i] == 10) {
                flush()
            } else if (line.size() < MAX_LINE_BYTES) {
                line.write(data[i])
            }
        }
    }

    @Override
    void flush() {
        if (line.size() > 0) {
            String value = new String(line.toByteArray(), StandardCharsets.UTF_8).trim()
            line.reset()
            onLine.call(value)
        }
    }

    @Override
    boolean isCancelled() {
        return Thread.currentThread().isInterrupted()
    }
}

class FastbotPageRecovery {
    private static final int SAMPLE_INTERVAL = 20
    private static final int MAX_INTERVENTIONS = 4
    private final int stuckSeconds
    private String activity
    private long unchangedSince
    private long nextSample
    private int[] reference
    private int matches
    private boolean triedBack
    int interventions

    FastbotPageRecovery(int stuckSeconds) {
        this.stuckSeconds = stuckSeconds
    }

    void changeActivity(String activity, long elapsed) {
        if (this.activity != activity) {
            this.activity = activity
            reset(elapsed)
        }
    }

    private void reset(long elapsed) {
        unchangedSince = elapsed
        nextSample = elapsed + Math.max(SAMPLE_INTERVAL, stuckSeconds - 2 * SAMPLE_INTERVAL)
        reference = null
        matches = 0
        triedBack = false
    }

    void check(long elapsed, Closure<int[]> capture, Closure<Boolean> recover) {
        if (!activity || elapsed < nextSample || interventions >= MAX_INTERVENTIONS) {
            return
        }
        int[] screen = capture.call()
        if (screen == null || (reference != null && !looksSame(reference, screen))) {
            reset(elapsed)
            return
        }
        nextSample = elapsed + SAMPLE_INTERVAL
        if (reference == null) {
            reference = screen
            return
        }
        matches++
        long unchanged = elapsed - unchangedSince
        if (matches >= 2 && unchanged >= stuckSeconds) {
            if (recover.call(activity, unchanged, triedBack)) {
                interventions++
                if (!triedBack) {
                    triedBack = true
                    matches = 0
                    return
                }
            }
            reset(elapsed)
        }
    }

    static int[] sampleScreen(def device) {
        def image = device.getScreenshot(5L, TimeUnit.SECONDS)
        if (image == null || image.width < 24 || image.height < 24) {
            return null
        }
        int[] sample = new int[402]
        sample[0] = image.width
        sample[1] = image.height
        int stride = (image.bpp as int).intdiv(8)
        int index = 2
        for (int row = 0; row < 20; row++) {
            // 跳过状态栏和导航栏，减少时钟变化的影响。
            int y = (image.height * (0.09d + row * 0.042d)) as int
            for (int col = 0; col < 20; col++) {
                int x = (image.width * (0.025d + col * 0.05d)) as int
                sample[index++] = image.getARGB((y * image.width + x) * stride)
            }
        }
        return sample
    }

    private static boolean looksSame(int[] previous, int[] current) {
        if (previous[0] != current[0] || previous[1] != current[1]) {
            return false
        }
        int changes = 0
        for (int i = 2; i < current.length; i++) {
            int a = previous[i]
            int b = current[i]
            if (Math.abs(((a >>> 16) & 255) - ((b >>> 16) & 255)) > 18 ||
                Math.abs(((a >>> 8) & 255) - ((b >>> 8) & 255)) > 18 ||
                Math.abs((a & 255) - (b & 255)) > 18) {
                if (++changes > 20) {
                    return false
                }
            }
        }
        return true
    }
}

String escapeReportText(String value) {
    // Sonic 的运行日志栏按 HTML 渲染，异常文本来自 App。
    return value.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
}

void reportFastbotAbnormal(String reason) {
    // Agent 2.7.2 用 WARN 上报。Server 收到这条步骤日志后将用例结果记为异常。
    androidStepHandler.setResultDetailStatus(2)
    androidStepHandler.log.sendStepLog(StepType.WARN, 'Fastbot 结果异常', escapeReportText(reason))
}

// 前置检查只查询状态并创建本轮目录，连接恢复后可以用同一个目录重试。
def runFastbotPreflight(def device, def log, String command, StringBuilder output) {
    String serial = device.serialNumber
    long reconnectDeadline = 0L
    Exception disconnect = null
    while (true) {
        def candidate = AndroidDeviceBridgeTool.getIDeviceByUdId(serial) ?: device
        if (candidate.getState()?.name() == 'ONLINE') {
            output.delete(0, output.length())
            try {
                candidate.executeShellCommand(command, new FastbotLineReceiver({ output.append(it).append('\n') }),
                    30L, TimeUnit.SECONDS)
                if (reconnectDeadline != 0L) {
                    log.sendStepLog(StepType.INFO, 'Fastbot ADB 已恢复连接', serial)
                }
                return candidate
            } catch (InterruptedException e) {
                throw e
            } catch (Exception e) {
                boolean retryable = e instanceof IOException ||
                    e.class.simpleName in ['TimeoutException', 'ShellCommandUnresponsiveException'] ||
                    ((e.message ?: '') =~ /(?i)device(?: '[^']+')? (?:not found|offline)/).find()
                if (candidate.getState()?.name() == 'ONLINE' && !retryable) {
                    throw e
                }
                disconnect = e
            }
        }
        if (reconnectDeadline == 0L) {
            reconnectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ADB_PREFLIGHT_WAIT_SECONDS)
            log.sendStepLog(StepType.WARN, 'Fastbot ADB 前置检查断开', "设备 ${serial}，等待连接恢复后重试")
        }
        if (System.nanoTime() >= reconnectDeadline) {
            throw new IllegalStateException("设备 ${serial} 在 ${ADB_PREFLIGHT_WAIT_SECONDS} 秒内未恢复 ADB 连接，请检查 Agent 上的设备状态", disconnect)
        }
        Thread.sleep(2000L)
    }
}

// 用独立的短 ADB 请求续期，日志回读和截图解析不会阻塞心跳。
ScheduledExecutorService startFastbotHeartbeat(def device, String runDir, String marker) {
    String serial = device.serialNumber
    Thread owner = Thread.currentThread()
    def scheduler = Executors.newSingleThreadScheduledExecutor({ Runnable callback ->
        Thread worker = new Thread(callback, "Fastbot 心跳 ${serial}")
        worker.setDaemon(true)
        return worker
    } as ThreadFactory)
    String ack = marker + ' HEARTBEAT'
    String probe = """
[ -s '${runDir}/agent-heartbeat' ] && [ ! -e '${runDir}/stop-requested' ] &&
    [ ! -e '${runDir}/round-finished' ] || exit 0
"""
    String renew = """
cat /proc/uptime > '${runDir}/agent-heartbeat.tmp' &&
    mv '${runDir}/agent-heartbeat.tmp' '${runDir}/agent-heartbeat' || exit 1
"""
    boolean previousAck = false
    scheduler.scheduleWithFixedDelay({
        if (!owner.isAlive() || owner.isInterrupted() || Thread.currentThread().isInterrupted()) {
            scheduler.shutdown()
            return
        }
        boolean renewThisTime = previousAck
        previousAck = false
        try {
            def candidate = AndroidDeviceBridgeTool.getIDeviceByUdId(serial) ?: device
            if (candidate.getState()?.name() == 'ONLINE') {
                boolean acknowledged = false
                String request = probe + (renewThisTime ? renew : '') + "echo '${ack}'"
                candidate.executeShellCommand(request,
                    new FastbotLineReceiver({ if (it == ack) acknowledged = true }), 5L, 4L, TimeUnit.SECONDS)
                previousAck = acknowledged
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt()
        } catch (Exception ignored) {
            // 探测失败后先重新获取回执，下一次才续期。
        }
    } as Runnable, 0L, 5L, TimeUnit.SECONDS)
    return scheduler
}

// Android 10+ 将设备任务和 ADB 日志连接独立运行，断线后按字节位置继续读取。
void runFastbotWithReconnect(def device, def log, String command, String runDir, String marker, int minutes,
                             FastbotLineReceiver receiver, Closure updateDevice, Closure finished) {
    String serial = device.serialNumber
    String startRunner = """
umask 077
cat > '${runDir}/runner.sh' <<'${marker}' || exit 1
${command}
${marker}
cat /proc/uptime > '${runDir}/agent-heartbeat' || exit 1
(
    trap '' HUP
    sh '${runDir}/runner.sh'
    printf '\\n%s\\n' '${marker} WORKER_FINISHED'
) </dev/null > '${runDir}/runner.log' 2>&1 &
printf '%s\\n' "\$!" > '${runDir}/runner.pid'
"""
    try {
        device.executeShellCommand(startRunner, new FastbotLineReceiver({}), 15L, 15L, TimeUnit.SECONDS)
    } catch (InterruptedException e) {
        throw e
    } catch (Exception ignored) {
        // 启动确认可能丢失，下一次只读取该轮日志，不重复启动任务。
    }

    int chunkSize = 65536
    long offset = 0L
    long lastResponse = System.nanoTime()
    long deadline = lastResponse + TimeUnit.MINUTES.toNanos(minutes + 12L)
    boolean reconnecting = false
    while (System.nanoTime() < deadline) {
        def candidate = AndroidDeviceBridgeTool.getIDeviceByUdId(serial) ?: device
        def chunk = new ByteArrayOutputStream()
        if (candidate.getState()?.name() == 'ONLINE') {
            String readLog = """
[ -f '${runDir}/runner.log' ] || exit 1
if [ -s '${runDir}/runner.pid' ] && ! kill -0 "\$(cat '${runDir}/runner.pid')" 2>/dev/null; then
    echo '${marker} STOPPED'
else
    echo '${marker} ACTIVE'
fi
tail -c +${offset + 1} '${runDir}/runner.log' | head -c ${chunkSize}
"""
            def output = [
                addOutput: { byte[] data, int start, int length -> chunk.write(data, start, length) },
                flush: { },
                isCancelled: { Thread.currentThread().isInterrupted() }
            ] as IShellOutputReceiver
            try {
                candidate.executeShellCommand(readLog, output, 8L, 8L, TimeUnit.SECONDS)
            } catch (InterruptedException e) {
                throw e
            } catch (Exception ignored) {
                // 已收到的字节仍可使用，下一次从新的读取位置继续。
            }
        }

        byte[] bytes = chunk.toByteArray()
        int headerEnd = 0
        while (headerEnd < bytes.length && bytes[headerEnd] != 10) {
            headerEnd++
        }
        String state = headerEnd < bytes.length ? new String(bytes, 0, headerEnd, StandardCharsets.UTF_8) : ''
        if (state in [marker + ' ACTIVE', marker + ' STOPPED']) {
            lastResponse = System.nanoTime()
            updateDevice.call(candidate)
            if (reconnecting) {
                log.sendStepLog(StepType.INFO, 'Fastbot 已恢复连接', '继续读取同一轮设备日志')
                reconnecting = false
            }
            int length = bytes.length - headerEnd - 1
            receiver.addOutput(bytes, headerEnd + 1, length)
            offset += length
            if (finished.call()) {
                return
            }
            if (state.endsWith(' STOPPED') && length == 0) {
                throw new IllegalStateException("设备端 Fastbot 已停止，未写出结束记录。日志目录 ${runDir}")
            }
            if (length == chunkSize) {
                continue
            }
        } else {
            if (!reconnecting) {
                log.sendStepLog(StepType.WARN, 'Fastbot 日志回读暂未响应', "最多等待 ${ADB_LOG_RECONNECT_SECONDS} 秒恢复日志回读")
                reconnecting = true
            }
            if (System.nanoTime() - lastResponse >= TimeUnit.SECONDS.toNanos(ADB_LOG_RECONNECT_SECONDS)) {
                throw new IllegalStateException("${ADB_LOG_RECONNECT_SECONDS} 秒内未恢复 Fastbot 日志连接。设备端连续 ${ADB_HEARTBEAT_GRACE_SECONDS} 秒无心跳会停止本轮，日志目录 ${runDir}")
            }
        }
        Thread.sleep(2000L)
    }
    throw new IllegalStateException("等待设备端 Fastbot 完成超时。日志目录 ${runDir}")
}

Map runFastbotRound(Map settings, String profile, int minutes, long seed) {
    String packageName = settings.packageName
    String scenario = settings.scenario
    boolean bugreport = settings.bugreport
    boolean performanceSnapshots = settings.performanceSnapshots
    boolean requireXPathActions = settings.requireXPathActions
    String entryUri = profile == 'stress' ? settings.stressEntryUri : settings.exploreEntryUri
    // URI 作为一个独立的 shell 参数传递。
    String entryArg = "'" + entryUri.replace("'", "'\\''") + "'"
    String entryFlags = entryUri ? "--intentaction android.intent.action.VIEW --intentdata ${entryArg}" : ''
    String launchIntent = entryUri ? "-a android.intent.action.VIEW -d ${entryArg}" : ''
    int throttleMs = settings.throttleOverrideMs != null ? settings.throttleOverrideMs : (profile == 'stress' ? 350 : 600)
    def device = androidStepHandler.iDevice
    def log = androidStepHandler.log
    if (device == null) {
        throw new IllegalStateException('Sonic 当前没有选中 Android 设备')
    }
    String serial = device.serialNumber

    def jars = ['/sdcard/monkeyq.jar', '/sdcard/framework.jar', '/sdcard/fastbot-thirdpart.jar']
    // Android 5.1 的 toolbox 没有 pidof。
    String processHelpers = '''
process_ids() {
    if command -v pidof >/dev/null 2>&1; then
        pidof "$@"
        return
    fi
    ps | while read -r user pid fields; do
        case "$pid" in ''|*[!0-9]*) continue ;; esac
        name=${fields##* }
        for process in "$@"; do
            if [ "$name" = "$process" ]; then
                echo "$pid"
                break
            fi
        done
    done
}
process_running() {
    [ -n "$(process_ids "$@")" ]
}
'''
    String timeoutHelper = '''
run_timed() (
    grace=$1
    limit=$2
    shift 2
    if command -v timeout >/dev/null 2>&1 && timeout --help 2>&1 | grep -q -- '-k'; then
        exec timeout -k "$grace" "$limit" "$@"
    fi
    "$@" &
    command_pid=$!
    (
        trap 'kill "$timer_pid" 2>/dev/null; exit' HUP INT TERM
        sleep "$limit" &
        timer_pid=$!
        wait "$timer_pid" || exit
        kill -TERM "$command_pid" 2>/dev/null || exit
        sleep "$grace" &
        timer_pid=$!
        wait "$timer_pid" || exit
        kill -KILL "$command_pid" 2>/dev/null || :
    ) &
    watchdog_pid=$!
    trap 'kill "$command_pid" "$watchdog_pid" 2>/dev/null; exit 130' HUP INT TERM
    wait "$command_pid"
    status=$?
    kill "$watchdog_pid" 2>/dev/null || :
    wait "$watchdog_pid" 2>/dev/null || :
    exit "$status"
)
'''
    String runId = UUID.randomUUID().toString()
    String runDir = "/sdcard/sonic-fastbot/${packageName}/${runId}"
    String marker = 'SONIC_FASTBOT_' + runId.replace('-', '_')
    // 校验内核记录的启动时间，避免 PID 复用后误停其他进程。
    String roundProcessHelpers = '''
proc_started_at() (
    IFS= read -r proc_line < "/proc/$1/stat" || exit 1
    set -- ${proc_line##*) }
    [ "$1" != Z ] && [ -n "${20}" ] && printf '%s\\n' "${20}"
) 2>/dev/null
round_pid() (
    read -r pid started < 'RUN_DIR/monkey.pid' || exit 1
    case "$pid:$started" in *[!0-9:]*|:*|*:) exit 1 ;; esac
    [ "$pid" -gt 1 ] && [ "$(proc_started_at "$pid")" = "$started" ] && printf '%s\\n' "$pid"
) 2>/dev/null
stop_round() (
    pid=$(round_pid) || exit 0
    kill -TERM "$pid" 2>/dev/null || :
    for poll in 1 2 3; do
        [ "$(round_pid)" = "$pid" ] || exit 0
        sleep 1
    done
    [ "$(round_pid)" = "$pid" ] || exit 0
    kill -KILL "$pid" 2>/dev/null || :
    sleep 1
    [ "$(round_pid)" != "$pid" ]
)
device_uptime() (
    read -r uptime rest < /proc/uptime || exit 1
    printf '%s\\n' "${uptime%%.*}"
)
'''.replace('RUN_DIR', runDir)
    // 独立的 Sonic 自定义脚本，在每次启动时从设备解析当前启用的组件。
    String launchHelpers = """
resolve_entry() {
    resolved=\$(run_timed 1 6 cmd package resolve-activity --brief "\$@" -p '${packageName}' 2>/dev/null | tail -n 1)
    case "\$resolved" in
        '${packageName}'/?*) printf '%s\\n' "\$resolved" ;;
        ''|'No activity found') ;;
        *)
            # 同优先级入口可能返回 Android 的选择器。按系统查询顺序选择目标包的候选组件。
            run_timed 1 3 cmd package query-activities --components "\$@" -p '${packageName}' 2>/dev/null |
                while IFS= read -r candidate; do
                    case "\$candidate" in
                        '${packageName}'/?*) printf '%s\\n' "\$candidate"; break ;;
                    esac
                done
            ;;
    esac
}
start_target() {
    launch_limit=\$1
    restart_app=\$2
    shift 2
    if [ "\$#" -eq 0 ]; then
        entry_kind=Launcher
        set -- -a android.intent.action.MAIN -c android.intent.category.LAUNCHER
    else
        entry_kind=深链
    fi

    # Android 10 的 help 可以正常打印帮助但返回非零，直接执行组件查询。
    if command -v cmd >/dev/null 2>&1; then
        if [ "\$entry_kind" = Launcher ]; then
            component=\$(resolve_entry "\$@")
            if [ -z "\$component" ]; then
                set -- -a android.intent.action.MAIN -c android.intent.category.MONKEY
                component=\$(resolve_entry "\$@")
            fi
        else
            # MATCH_DEFAULT_ONLY 与隐式 ACTION_VIEW 启动的匹配规则一致。
            component=\$(resolve_entry --query-flags 65536 "\$@")
        fi
        if [ -z "\$component" ]; then
            printf 'Error: 目标包 ${packageName} 没有可解析的%s入口。\\n' "\$entry_kind"
            return 1
        fi
        printf '%s %s\\n' '${marker} APP_ENTRY' "\$component"
        set -- "\$@" -n "\$component"
    else
        printf '%s %s\\n' '${marker} APP_ENTRY' '${packageName}（设备无组件查询命令，按包名启动）'
        set -- "\$@" -p '${packageName}'
    fi
    if [ "\$restart_app" -eq 1 ]; then
        set -- -S "\$@"
    fi

    launch_output=\$(run_timed 3 \$launch_limit am start "\$@" 2>&1)
    launch_status=\$?
    printf '%s\\n' "\$launch_output"
    if [ "\$launch_status" -ne 0 ]; then
        return "\$launch_status"
    fi
    ! printf '%s\\n' "\$launch_output" | grep -Eq '^[[:space:]]*(Error|Exception|Status: timeout)'
}
focused_window() {
    run_timed 1 3 dumpsys window displays 2>/dev/null | grep -m 1 'mCurrentFocus=Window' ||
        run_timed 1 3 dumpsys window windows 2>/dev/null | grep -m 1 'mCurrentFocus=Window'
}
"""
    StringBuilder preflight = new StringBuilder()
    String check = """
${processHelpers}
pm path '${packageName}' | grep -q '^package:' || { echo '未安装目标包 ${packageName}'; exit 1; }
for jar in ${jars.join(' ')}; do
    [ -r "\$jar" ] && [ -s "\$jar" ] || { echo "缺少或无法读取 \$jar，请先在该设备运行 fastbot-init.groovy"; exit 1; }
done
if command -v sha256sum >/dev/null && monkey_hash=\$(sha256sum /sdcard/monkeyq.jar 2>/dev/null); then
    echo "MONKEY_SHA256 \${monkey_hash%% *}"
fi
if process_running com.android.commands.monkey; then
    echo '设备上仍有 Fastbot 进程，请等上一轮结束后再运行'
    exit 1
fi
${requireXPathActions ? "test -s /sdcard/max.xpath.actions || { echo '缺少 /sdcard/max.xpath.actions'; exit 1; }" : ''}
mkdir -p '${runDir}' || exit 1
echo "ANDROID_API \$(getprop ro.build.version.sdk)"
for config in /data/local/tmp/max.config /sdcard/max.config; do
    [ ! -f "\$config" ] || echo "CONFIG \$config"
done
[ ! -s '/sdcard/fastbot_${packageName}.fbm' ] || echo 'MODEL_PRESENT'
[ ! -s /sdcard/max.valid.strings ] || echo 'STRINGS_PRESENT'
echo '${marker} READY'
    """
    device = runFastbotPreflight(device, log, check, preflight)
    List<String> preflightLines = preflight.toString().readLines()
    if (!preflightLines.contains(marker + ' READY')) {
        throw new IllegalStateException("Fastbot 前置检查失败：${preflight.toString().trim()}")
    }
    String deviceMonkeySha256 = preflightLines.find { it ==~ /MONKEY_SHA256 [0-9a-f]{64}/ }?.substring('MONKEY_SHA256 '.length())
    if (settings.agentMonkeySha256 && deviceMonkeySha256) {
        if (deviceMonkeySha256 != settings.agentMonkeySha256) {
            throw new IllegalStateException('手机上的 /sdcard/monkeyq.jar 与 Agent 上的文件不同，请在该设备重新运行 fastbot-init.groovy。')
        }
        log.sendStepLog(StepType.INFO, 'Fastbot JAR 校验', '手机和 Agent 上的 monkeyq.jar 一致')
    }
    def deviceConfigs = preflightLines.findAll { it.startsWith('CONFIG ') }.collect { it.substring(7) }
    if (deviceConfigs) {
        log.sendStepLog(StepType.WARN, 'Fastbot 设备配置优先',
            "${deviceConfigs.join(', ')} 可覆盖本轮 -D 参数。对比压力轮时请核对同名配置项。")
    }

    String targetProcess = Pattern.quote(packageName) + /(?::[\w.$-]+)?/
    Pattern fastbotIssue = ~/(?:^|\s)(CRASH|NOT RESPONDING|ANR):\s+(${targetProcess})\s+\(pid\s+(\d+)\)/
    Pattern androidIssue = ~/(?:\s|^)(am_crash|am_anr)\s*:\s*\[\s*\d+\s*,\s*(\d+)\s*,\s*(${targetProcess})\s*,/
    Pattern javaCrash = ~/\bAndroidRuntime\s*:\s*Process:\s*(${targetProcess}),\s*PID:\s*(\d+)\b/
    Pattern nativeCrash = ~/\bDEBUG\s*:\s*pid:\s*(\d+),.*>>>\s*(${targetProcess})\s*<<</
    Pattern anrHeader = ~/^ANR in (${targetProcess})(?=\s|$).*/
    Map findings = [:]
    Long lastEventId = null
    String lastActivity = null
    // 每轮独立目录。只标记故障前后两个片段，等编码器关闭后再上传。
    def mediaShell = { String cmd ->
        List lines = []
        device.executeShellCommand("cd '${runDir}' || exit 1; " + cmd,
            new FastbotLineReceiver({ lines << it }), 10L, TimeUnit.SECONDS)
        lines
    }
    def captureIssue = { Map issue, String name ->
        issue.media = []
        try {
            def lines = mediaShell('''
                if [ -f frames ]; then
                    i=$(cat frames)
                    for k in 3 2 1 0; do
                        src="frame-$((i-k)).png"
                        [ -s "$src" ] && cp "$src" "NAME-before-$k.png" && echo "NAME-before-$k.png"
                    done
                fi
                n=$(cat segment 2>/dev/null || echo 0)
                for i in $((n-1)) "$n"; do
                    if [ "$i" -gt 0 ]; then
                        touch "keep-$i" && echo "clip-$i.mp4"
                    fi
                done
                screencap -p NAME.png && echo NAME.png
            '''.replace('NAME', name))
            issue.media = lines.findAll { it == name + '.png' || it.startsWith(name + '-before-') || it ==~ /clip-\d+\.mp4/ }
        } catch (Exception e) {
            issue.captureError = e.class.simpleName
        }
    }
    boolean replayingEvents = false
    boolean workerFinished = false
    def recordIssue = { String kind, String process, String pid, String detail ->
        String key = "${kind}/${process}/${pid}".toString()
        if (!findings.containsKey(key)) {
            // 之后的设备中断或取证异常不会覆盖已确认的 App 故障。
            androidStepHandler.setResultDetailStatus(3)
            findings[key] = [pid: pid, kind: kind, header: detail.take(700), frames: []]
            if (!replayingEvents) {
                findings[key].event = lastEventId
                findings[key].activity = lastActivity
                captureIssue(findings[key], "issue-${findings.size()}".toString())
            }
        }
        return findings[key]
    }

    def recordAndroidIssue = { String message ->
        def event = androidIssue.matcher(message)
        def runtime = javaCrash.matcher(message)
        def nativeSignal = nativeCrash.matcher(message)
        if (event.find()) {
            recordIssue(event.group(1) == 'am_crash' ? 'Crash' : 'ANR', event.group(3), event.group(2), message)
            return true
        }
        if (runtime.find()) {
            recordIssue('Crash', runtime.group(1), runtime.group(2), message)
            return true
        }
        if (nativeSignal.find()) {
            recordIssue('Crash', nativeSignal.group(2), nativeSignal.group(1), message)
            return true
        }
        return false
    }

    Integer exitCode = null
    Long eventCount = null
    String coverage = null
    String fastbotVersion = null
    Set<String> totalActivities = new LinkedHashSet<>()
    Set<String> exploredActivities = new LinkedHashSet<>()
    Set<String> observedActivities = new LinkedHashSet<>()
    Map<String, Integer> actionCounts = [:].withDefault { 0 }
    long startedAt = System.nanoTime()
    long lastDiscoverySecond = 0
    long nextProgressSecond = 300
    Set<String> activitySection = null
    String issueSummary = null
    long summarizedCrashes = 0
    long summarizedAnrs = 0
    String automationConflict = null
    String launchFailure = null
    boolean incompatibleRotationApi = false
    Map activeIssue = null
    String pendingAnrHeader = null
    String pendingAnrProcess = null
    boolean logcatOk = false
    boolean logcatFallback = false
    Set<String> performanceCollected = new LinkedHashSet<>()
    Set<String> compatibilityWarnings = new LinkedHashSet<>()
    List<String> tail = []
    // 已显式配置 XPath 引导的轮次由 Fastbot 的动作序列控制，不插入额外动作。
    FastbotPageRecovery recovery = settings.stuckPageSeconds > 0 && !requireXPathActions
        ? new FastbotPageRecovery(settings.stuckPageSeconds as int) : null
    boolean recoveryWarningLogged = false
    def captureScreen = { -> FastbotPageRecovery.sampleScreen(device) }
    def recoverPage = { String activity, long seconds, boolean restart ->
        String component = "${packageName}/${activity}"
        String shortComponent = activity.startsWith(packageName + '.')
            ? "${packageName}/${activity.substring(packageName.length())}" : component
        String action = restart ? "start_target 3 1 ${launchIntent}" : 'input keyevent 4'
        // 再核对当前焦点与 Fastbot 进程，避免把返回键发给系统或其他 App。
        String request = """
${processHelpers}
${timeoutHelper}
process_running com.android.commands.monkey || exit 1
${launchHelpers}
focus=\$(focused_window)
case "\$focus" in
    *' ${component}}'*|*' ${shortComponent}}'*|*' ${component} '*|*' ${shortComponent} '*) ;;
    *) exit 1 ;;
esac
${action}
status=\$?
[ "\$status" -eq 0 ] && echo '${marker} PAGE_RECOVERED'
"""
        List<String> result = []
        device.executeShellCommand(request, new FastbotLineReceiver({ result << it }), 25L, TimeUnit.SECONDS)
        if (!result.contains(marker + ' PAGE_RECOVERED')) {
            return false
        }
        log.sendStepLog(StepType.INFO, 'Fastbot 卡页干预',
            "模式=${profile}, Activity=${activity}, 画面无明显变化约 ${seconds}s, event=${lastEventId}, " +
            "操作=${restart ? '重新打开 App' : '按返回键'}, seed=${seed}")
        return true
    }
    def receiver = new FastbotLineReceiver({ String line ->
        String message = line.replaceFirst(/^\[Fastbot\](?:\[[^\]]+\])?\s*/, '')
        message = message.replaceFirst(/^\*\*\* (?:ERROR|WARNING|INFO|DEBUG) \*\*\*\s*/, '')
        message = message.replaceFirst(/^\/\/\s*/, '')
        if (message.startsWith(marker + ' EXIT ')) {
            replayingEvents = true
            exitCode = message.substring((marker + ' EXIT ').length()).toInteger()
        } else if (message == marker + ' WORKER_FINISHED') {
            workerFinished = true
        } else if (message.startsWith(marker + ' APP_ENTRY ')) {
            log.sendStepLog(StepType.INFO, 'Fastbot 启动入口',
                message.substring((marker + ' APP_ENTRY ').length()))
        } else if (message == marker + ' SHADE_COLLAPSED') {
            log.sendStepLog(StepType.INFO, 'Fastbot 收起通知栏', '等待目标 App 获得窗口焦点')
        } else if (message == marker + ' SWIPE_UNLOCKED') {
            log.sendStepLog(StepType.INFO, 'Fastbot 滑动解锁', '无密码锁屏已解除')
        } else if (message.startsWith(marker + ' APP_START_RETRY ')) {
            log.sendStepLog(StepType.WARN, 'Fastbot 目标 App 启动重试',
                message.substring((marker + ' APP_START_RETRY ').length()))
        } else if (message.startsWith(marker + ' APP_READY ')) {
            log.sendStepLog(StepType.INFO, 'Fastbot 目标 App 已进入前台',
                message.substring((marker + ' APP_READY ').length()))
        } else if (message.startsWith(marker + ' APP_LEFT ')) {
            log.sendStepLog(StepType.INFO, 'Fastbot 检测到离开 App，开始恢复前台', message.substring((marker + ' APP_LEFT ').length()))
        } else if (message == marker + ' CAMERA_BACK') {
            log.sendStepLog(StepType.INFO, 'Fastbot 尝试退出系统相机', '已发送返回键，检查目标 App 是否恢复前台')
        } else if (message.startsWith(marker + ' APP_RETURNED ')) {
            log.sendStepLog(StepType.INFO, 'Fastbot 已返回目标 App', message.substring((marker + ' APP_RETURNED ').length()))
        } else if (message.startsWith(marker + ' ROUND_STOPPED ')) {
            launchFailure = message.substring((marker + ' ROUND_STOPPED ').length())
        } else if (message.startsWith(marker + ' APP_BLOCKED ')) {
            launchFailure = message.substring((marker + ' APP_BLOCKED ').length())
        } else if (message == marker + ' LOGCAT_OK') {
            logcatOk = true
        } else if (message == marker + ' LOGCAT_FALLBACK') {
            logcatFallback = true
        } else if (message in [marker + ' PERF_BEFORE', marker + ' PERF_AFTER']) {
            performanceCollected.add(message.substring(marker.length() + 1))
        } else {
            tail << message.take(300)
            if (tail.size() > 12) {
                tail.remove(0)
            }
            def activityCoverage = message =~ /(?i)^Activity of Coverage\s*:\s*(\d+(?:\.\d+)?)\s*%/
            def events = message =~ /^Events injected:\s*(\d+)/
            def summary = message =~ /(?i)^App appears\s+(\d+)\s+crash(?:es)?\s*,\s*(\d+)\s+anrs?\b/
            def fastbot = fastbotIssue.matcher(message)
            def anr = anrHeader.matcher(message)
            def event = message =~ /^Event id:\s*(\d+)/
            def activity = message =~ /^current activity is\s+([\w.$]+)/
            def action = message =~ /^action type:\s*([A-Z][A-Z0-9_]*)\b/
            def listedActivity = message =~ /^\d+\s+([\w.$]+)$/
            if (activityCoverage.find()) {
                coverage = activityCoverage.group(1) + '%'
                activitySection = null
            } else if (message.startsWith('@Version:')) {
                fastbotVersion = message.substring('@Version:'.length()).trim().take(100)
            } else if (events.find()) {
                eventCount = events.group(1).toLong()
            } else if (event.find()) {
                lastEventId = event.group(1).toLong()
                activeIssue = null
                pendingAnrHeader = null
                long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt)
                if (elapsed >= nextProgressSecond) {
                    int discoveredCount = observedActivities.size()
                    String idle = discoveredCount ? "，距上次发现 ${elapsed - lastDiscoverySecond}s" : ''
                    log.sendStepLog(StepType.INFO, 'Fastbot 探索进度',
                        "已运行 ${elapsed}s，事件编号 ${lastEventId}，实时发现 ${discoveredCount} 个 Activity${idle}")
                    nextProgressSecond = elapsed + 300
                }
            } else if (activity.find()) {
                lastActivity = activity.group(1)
                long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt)
                recovery?.changeActivity(lastActivity, elapsed)
                if (observedActivities.add(lastActivity)) {
                    lastDiscoverySecond = elapsed
                }
            } else if (action.find()) {
                String actionName = action.group(1)
                actionCounts[actionName]++
                if (recovery != null) {
                    long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt)
                    if (elapsed < minutes * 60L - 15L) {
                        try {
                            recovery.check(elapsed, captureScreen, recoverPage)
                        } catch (Exception error) {
                            if (!recoveryWarningLogged) {
                                log.sendStepLog(StepType.WARN, 'Fastbot 卡页检测本轮已停用', error.toString())
                                recoveryWarningLogged = true
                            }
                            recovery = null
                        }
                    }
                }
            } else if (summary.find() && (summary.group(1).toLong() > 0 || summary.group(2).toLong() > 0)) {
                issueSummary = message
                summarizedCrashes = summary.group(1).toLong()
                summarizedAnrs = summary.group(2).toLong()
            } else if (fastbot.find()) {
                activeIssue = recordIssue(fastbot.group(1) == 'CRASH' ? 'Crash' : 'ANR', fastbot.group(2), fastbot.group(3), message)
                activeIssue.event = lastEventId
                activeIssue.activity = lastActivity
            } else if (anr.find()) {
                pendingAnrProcess = anr.group(1)
                pendingAnrHeader = message
            } else if (pendingAnrHeader && message ==~ /PID:\s*\d+/) {
                activeIssue = recordIssue('ANR', pendingAnrProcess, message.substring(4).trim(), pendingAnrHeader)
                activeIssue.header = pendingAnrHeader.take(700)
                activeIssue.event = lastEventId
                activeIssue.activity = lastActivity
                pendingAnrHeader = null
            } else if (activeIssue && (message.startsWith('Reason:') || message.startsWith('Short Msg:'))) {
                activeIssue.reason = message.take(500)
            } else if (activeIssue && message.startsWith('Long Msg:')) {
                activeIssue.detail = message.take(1300)
            } else if (activeIssue && (message.startsWith('at ') || message.startsWith('Caused by:') ||
                message.startsWith('Suppressed:') || message ==~ /\.\.\. \d+ more/)) {
                if (activeIssue.frames.size() < 28) {
                    activeIssue.frames << message.take(370)
                }
            } else if (recordAndroidIssue(message)) {
                activeIssue = null
            } else if (message =~ /(?i)^explored\s*(?:app\s+)?activit(?:y|ies)\b/) {
                activitySection = exploredActivities
            } else if (message =~ /(?i)^total\s*(?:app\s+)?activit(?:y|ies)\b/) {
                activitySection = totalActivities
            } else if (activitySection != null && listedActivity.find()) {
                activitySection.add(listedActivity.group(1))
            } else if (message.contains('UiAutomationService') && message.contains('already registered')) {
                automationConflict = message.take(500)
            } else if (message.contains('NoSuchMethodError') &&
                (message.contains('freezeRotation(') || message.contains('thawRotation('))) {
                incompatibleRotationApi = true
            } else if (message.contains('NoSuchMethodException') && compatibilityWarnings.size() < 5) {
                compatibilityWarnings.add(message.take(300))
            }
        }
    })

    String runFlags = [entryFlags, bugreport ? '--bugreport' : ''].findAll { it }.join(' ')
    String openApp = """
    ${launchHelpers}
    fail_launch() {
        printf '%s %s\\n' '${marker} APP_BLOCKED' "\$1"
        echo 1 > '${runDir}/exit-code'
        exit 1
    }
    keyguard_state() {
        policy=\$(run_timed 1 3 dumpsys window policy 2>/dev/null |
            sed -n '/^[[:space:]]*KeyguardServiceDelegate:*[[:space:]]*\$/,\$p' | head -n 10)
        if printf '%s\\n' "\$policy" | grep -qx '[[:space:]]*showing=false[[:space:]]*'; then
            echo unlocked
        elif printf '%s\\n' "\$policy" | grep -qx '[[:space:]]*showing=true[[:space:]]*'; then
            if printf '%s\\n' "\$policy" | grep -qx '[[:space:]]*secure=false[[:space:]]*' &&
                printf '%s\\n' "\$policy" | grep -qx '[[:space:]]*occluded=false[[:space:]]*'; then
                echo swipe
            elif printf '%s\\n' "\$policy" | grep -qx '[[:space:]]*secure=true[[:space:]]*'; then
                echo credential
            fi
        fi
    }
    swipe_unlock() {
        size=\$(run_timed 1 3 dumpsys window displays 2>/dev/null |
            sed -nE '/^[[:space:]]*Display: mDisplayId=0([[:space:]]|\$)/,/^[[:space:]]*Display: mDisplayId=/s/.*[[:space:]]cur=([0-9]+x[0-9]+).*/\\1/p' |
            head -n 1)
        if [ -z "\$size" ]; then
            size=\$(run_timed 1 3 wm size 2>/dev/null |
                sed -n 's/.* size: \\([0-9][0-9]*x[0-9][0-9]*\\)[[:space:]]*\$/\\1/p' | tail -n 1)
        fi
        [ -n "\$size" ] || fail_launch '无法读取屏幕尺寸，请手动滑动解锁后重跑。'
        width=\${size%x*}
        height=\${size#*x}
        x=\$((width / 2))
        sleep 1
        # 再检查一次，避免锁屏刚好被手动解开时滑到应用界面。
        case "\$(keyguard_state)" in
            unlocked) return ;;
            credential) fail_launch '设备锁屏需要凭据，请手动解锁后重跑。' ;;
            swipe) ;;
            *) fail_launch '无法确认设备的锁屏状态，请手动解锁后重跑。' ;;
        esac
        run_timed 1 3 input swipe "\$x" "\$((height * 85 / 100))" "\$x" "\$((height * 25 / 100))" 350 ||
            fail_launch '发送锁屏上滑手势失败，请手动解锁后重跑。'
        for check in 1 2 3 4 5 6; do
            if [ "\$(keyguard_state)" = unlocked ]; then
                echo '${marker} SWIPE_UNLOCKED'
                return
            fi
            sleep 1
        done
        fail_launch '已尝试上滑，系统仍未报告解锁，请检查锁屏界面。'
    }
    launch_app() {
        launch_attempt=1
        while :; do
            launch_output=\$(start_target ${APP_START_TIMEOUT_SECONDS} 0 ${launchIntent})
            launch_status=\$?
            printf '%s\\n' "\$launch_output"
            [ "\$launch_status" -ne 0 ] || return 0
            if [ "\$launch_attempt" -ge ${APP_START_ATTEMPTS} ]; then
                fail_launch "尝试启动 \$launch_attempt 次后仍无法打开 ${packageName}（退出码 \$launch_status）：\$(printf '%s\\n' "\$launch_output" | tail -n 1)"
            fi
            printf '%s %s\\n' '${marker} APP_START_RETRY' "第 \$launch_attempt 次启动失败，等待后重试"
            launch_attempt=\$((launch_attempt + 1))
            sleep 2
        done
    }

    run_timed 1 3 input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || :
    case "\$(keyguard_state)" in
        swipe) swipe_unlock ;;
        credential) fail_launch '设备锁屏需要凭据，请手动解锁后重跑。' ;;
    esac
    launch_app

    attempt=0
    shade_attempted=0
    while :; do
        focus=\$(focused_window)
        if [ -z "\$focus" ]; then
            focus=\$(run_timed 1 3 dumpsys activity activities 2>/dev/null | grep -E -m 1 '(topResumedActivity|mResumedActivity)[=:][[:space:]]*ActivityRecord')
        fi
        case "\$focus" in
            *' ${packageName}/'*)
                printf '%s %s\\n' '${marker} APP_READY' "\$focus"
                break
                ;;
            *' NotificationShade '*|*' NotificationShade}'|*' StatusBar '*|*' StatusBar}')
                if [ "\$shade_attempted" -eq 0 ]; then
                    shade_attempted=1
                    case "\$(keyguard_state)" in
                        swipe)
                            swipe_unlock
                            launch_app
                            ;;
                        credential) fail_launch '设备锁屏需要凭据，请手动解锁后重跑。' ;;
                        *)
                            if run_timed 1 3 cmd statusbar collapse >/dev/null 2>&1; then
                                echo '${marker} SHADE_COLLAPSED'
                            fi
                            ;;
                    esac
                fi
                ;;
        esac
        attempt=\$((attempt + 1))
        if [ "\$attempt" -ge ${APP_READY_CHECKS} ]; then
            fail_launch "目标 App ${packageName} 在 ${APP_READY_CHECKS} 次检查后仍未进入前台。请检查设备是否锁屏、App 是否启动失败或弹出系统提示。当前前台：\${focus:-未识别}"
        fi
        sleep 1
    done
"""
    // Driver 会话关闭后，OPPO Android 10 上仍可能留有持有 UiAutomation 的 instrumentation 进程。
    String releaseUia = processHelpers + '''
am force-stop io.appium.uiautomator2.server && am force-stop io.appium.uiautomator2.server.test || exit 1
attempt=0
while process_running io.appium.uiautomator2.server io.appium.uiautomator2.server.test; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 20 ]; then
        echo 'UIAutomator2 进程在停止后仍未退出'
        exit 1
    fi
    sleep 1
done
sleep 1
echo 'UIA_RELEASED'
    '''
    // AOSP app_process 在 /system/bin 前接收 VM 参数。Fastbot 的 max.config 优先于 JVM 默认属性。
    String vmFlags = '-Dmax.doMutationWifiFuzzing=0 -Dmax.doMutationAirplaneFuzzing=0'
    if (profile == 'stress') {
        vmFlags += ' -Dmax.fuzzingRate=0.08 -Dmax.doRotateFuzzing=0.30 -Dmax.doAppSwitchFuzzing=0.35'
    }
    String snapshotFunction = '''
snapshot() {
    echo "time=$(date '+%Y-%m-%d %H:%M:%S')"
    echo "pid=$(process_ids 'APP_PACKAGE')"
    echo '[meminfo]'
    run_timed 1 8 dumpsys meminfo 'APP_PACKAGE' || echo "meminfo exit=$?"
    echo '[gfxinfo]'
    run_timed 1 8 dumpsys gfxinfo 'APP_PACKAGE' framestats || echo "gfxinfo exit=$?"
    echo '[thermalservice]'
    run_timed 1 8 dumpsys thermalservice || echo "thermalservice exit=$?"
}
    '''.replace('APP_PACKAGE', packageName)
    // 由设备端约束最长时长，退出码单独传回以免被日志管道覆盖。
    String recorder = '''
(
    cd 'RUN_DIR' || exit 1
    n=0
    while [ ! -f stop-video ]; do
        n=$((n+1))
        old=$((n-2))
        if [ "$old" -gt 0 ] && [ ! -f "keep-$old" ]; then rm -f "clip-$old.mp4"; fi
        echo "$n" > segment.tmp && mv segment.tmp segment || exit 1
        screenrecord --bit-rate 2000000 --time-limit 30 "clip-$n.mp4" </dev/null &
        encoder=$!
        echo "$encoder" > encoder.pid
        wait "$encoder" || break
        rm -f encoder.pid
        [ -s "clip-$n.mp4" ] || break
    done
    rm -f encoder.pid
    # 部分云手机禁用 screenrecord。保留最近四张画面供故障时复制。
    if [ ! -f stop-video ]; then
        [ -s "clip-$n.mp4" ] || rm -f segment
        i=0
        while [ ! -f stop-video ]; do
            i=$((i+1))
            screencap -p "frame-$i.png" || break
            echo "$i" > frames.tmp && mv frames.tmp frames || break
            if [ "$i" -gt 4 ]; then rm -f "frame-$((i-4)).png"; fi
            sleep 2
        done
    fi
) > 'RUN_DIR/video.log' 2>&1 &
video_pid=$!
stop_video() {
    touch 'RUN_DIR/stop-video'
    if kill -0 "$video_pid" 2>/dev/null && [ -s 'RUN_DIR/encoder.pid' ]; then
        encoder=$(cat 'RUN_DIR/encoder.pid')
        case "$encoder" in
            ''|*[!0-9]*) ;;
            *) [ "$(cat "/proc/$encoder/comm" 2>/dev/null)" = screenrecord ] && kill -2 "$encoder" 2>/dev/null || : ;;
        esac
    fi
    wait "$video_pid" 2>/dev/null || :
}
    '''.replace('RUN_DIR', runDir)
    String androidApi = preflightLines.find { it ==~ /ANDROID_API \d+/ }?.substring('ANDROID_API '.length()) ?: '未知'
    boolean detachedRunner = androidApi.isInteger() && androidApi.toInteger() >= 29
    String startMonkey = """
${roundProcessHelpers}
started=\$(proc_started_at "\$\$") || exit 1
printf '%s %s\\n' "\$\$" "\$started" > '${runDir}/monkey.pid.tmp' &&
    mv '${runDir}/monkey.pid.tmp' '${runDir}/monkey.pid' || exit 1
[ ! -e '${runDir}/stop-requested' ] || exit 130
exec "\$@"
"""
    String startMonkeyArg = "'" + startMonkey.replace("'", "'\\''") + "'"
    String roundWatchers = """
${roundProcessHelpers}
watch_round() {
    clock=\$(device_uptime) || clock=0
    hard_deadline=\$((clock + ${(minutes + 10L) * 60L}))
    while kill -0 "\$monkey_pid" 2>/dev/null; do
        if ! round_pid >/dev/null; then
            sleep 1
            continue
        fi
        clock=\$(device_uptime) || break
        if [ -e '${runDir}/stop-requested' ]; then
            reason=\$(cat '${runDir}/stop-reason' 2>/dev/null)
            printf '%s %s\\n' '${marker} ROUND_STOPPED' "\${reason:-已收到停止请求}"
            break
        fi
        if [ "\$clock" -ge "\$hard_deadline" ]; then
            echo '${marker} ROUND_STOPPED Fastbot 已达到设备端运行上限'
            break
        fi
        if [ '${detachedRunner ? 1 : 0}' -eq 1 ]; then
            read -r heartbeat rest < '${runDir}/agent-heartbeat' || heartbeat=
            heartbeat=\${heartbeat%%.*}
            case "\$heartbeat" in ''|*[!0-9]*) heartbeat=0 ;; esac
            if [ "\$((clock - heartbeat))" -ge ${ADB_HEARTBEAT_GRACE_SECONDS} ]; then
                echo '${marker} ROUND_STOPPED 连续 ${ADB_HEARTBEAT_GRACE_SECONDS} 秒未收到 Agent ADB 心跳'
                break
            fi
        fi
        sleep 2
    done
    if [ ! -e '${runDir}/round-finished' ] && round_pid >/dev/null; then
        touch '${runDir}/stop-requested'
        stop_round
    fi
}
watch_foreground() {
    outside_samples=0
    relaunches=0
    while [ ! -e '${runDir}/stop-requested' ] && kill -0 "\$monkey_pid" 2>/dev/null; do
        focus=\$(focused_window)
        if [ -z "\$focus" ]; then
            focus=\$(run_timed 1 3 dumpsys activity activities 2>/dev/null | grep -E -m 1 '(topResumedActivity|mResumedActivity)[=:][[:space:]]*ActivityRecord')
        fi
        case "\$focus" in
            *' ${packageName}/'*)
                if [ "\$relaunches" -gt 0 ]; then
                    printf '%s %s\\n' '${marker} APP_RETURNED' "\$focus"
                fi
                outside_samples=0
                relaunches=0
                ;;
            *' com.android.systemui/'*|*' NotificationShade '*|*' NotificationShade}'|*' StatusBar}'|*' StatusBar '*)
                outside_samples=0
                ;;
            *)
                if printf '%s\\n' "\$focus" | grep -Eq '[[:space:]][[:alnum:]_.]+/[[:alnum:]_.\$]+'; then
                    outside_samples=\$((outside_samples + 1))
                else
                    outside_samples=0
                fi
                if [ "\$outside_samples" -ge ${APP_OUTSIDE_SAMPLES} ] && [ ! -e '${runDir}/stop-requested' ] &&
                    [ ! -e '${runDir}/round-finished' ] && round_pid >/dev/null; then
                    outside_samples=0
                    current_focus=\$(focused_window)
                    if [ -n "\$current_focus" ] && [ "\$current_focus" != "\$focus" ]; then
                        continue
                    fi
                    if [ "\$relaunches" -ge ${APP_RECOVERY_ATTEMPTS} ]; then
                        printf '%s\\n' "尝试恢复 ${APP_RECOVERY_ATTEMPTS} 次后目标 App 仍未进入前台。当前前台：\$focus" > '${runDir}/stop-reason'
                        touch '${runDir}/stop-requested'
                        return
                    fi
                    printf '%s %s\\n' '${marker} APP_LEFT' "\$focus"
                    relaunches=\$((relaunches + 1))
                    case "\$current_focus" in
                        *' com.oppo.camera/'*|*' com.oplus.camera/'*|*' com.android.camera/'*|*' com.android.camera2/'*|*' com.google.android.GoogleCamera/'*)
                            if [ ! -e '${runDir}/stop-requested' ] && round_pid >/dev/null &&
                                run_timed 1 3 input keyevent 4 >/dev/null 2>&1; then
                                echo '${marker} CAMERA_BACK'
                                sleep 1
                                case "\$(focused_window)" in
                                    *' ${packageName}/'*) continue ;;
                                esac
                            fi
                            ;;
                    esac
                    if [ ! -e '${runDir}/stop-requested' ] && round_pid >/dev/null; then
                        start_target 12 0 ${launchIntent} || :
                    fi
                fi
                ;;
        esac
        sleep 2
    done
}
stop_watchers() {
    touch '${runDir}/round-finished'
    kill "\$guard_pid" "\$foreground_pid" 2>/dev/null || :
    wait "\$guard_pid" "\$foreground_pid" 2>/dev/null || :
}
"""
    String command = """
umask 077
${roundProcessHelpers}
worker_started=\$(proc_started_at "\$\$") || exit 1
printf '%s %s\\n' "\$\$" "\$worker_started" > '${runDir}/worker.identity.tmp' &&
    mv '${runDir}/worker.identity.tmp' '${runDir}/worker.identity' || exit 1
${processHelpers}
${timeoutHelper}
${performanceSnapshots ? snapshotFunction : ''}
${performanceSnapshots ? "snapshot > '${runDir}/performance-before.txt' 2>&1 && echo '${marker} PERF_BEFORE'" : ''}
start=\$(date '+%m-%d %H:%M:%S.000')
logcat -b events -v threadtime -T "\$start" am_crash:I am_anr:I '*:S' > '${runDir}/logcat-events.log' 2> '${runDir}/logcat-events.err' &
events_pid=\$!
logcat -b crash -v threadtime -T "\$start" > '${runDir}/logcat-crash.log' 2> '${runDir}/logcat-crash.err' &
crash_pid=\$!
stop_logcat() {
    kill "\$events_pid" "\$crash_pid" 2>/dev/null || :
    wait "\$events_pid" "\$crash_pid" 2>/dev/null || :
}
${recorder}
if command -v tail >/dev/null 2>&1; then
    tail -n +1 -f '${runDir}/logcat-events.log' 2>/dev/null &
else
    logcat -b events -v threadtime -T "\$start" am_crash:I am_anr:I '*:S' 2>/dev/null &
fi
watch_pid=\$!
stop_media() {
    kill "\$watch_pid" 2>/dev/null || :
    wait "\$watch_pid" 2>/dev/null || :
    stop_video
}
trap 'stop_logcat; stop_media' EXIT
trap 'exit 1' HUP INT TERM
write_fastbot_log() {
    if command -v tee >/dev/null 2>&1; then
        tee '${runDir}/fastbot.log'
    else
        while IFS= read -r line || [ -n "\$line" ]; do
            printf '%s\\n' "\$line" && printf '%s\\n' "\$line" >&3 || return 1
        done 3>'${runDir}/fastbot.log'
    fi
}
(
    [ ! -e '${runDir}/stop-requested' ] || exit 130
    ${openApp}
    ${roundWatchers}
    CLASSPATH='${jars.join(':')}' sh -c ${startMonkeyArg} fastbot app_process ${vmFlags} /system/bin com.android.commands.monkey.Monkey \\
        -p '${packageName}' --agent reuseq -s ${seed} --running-minutes ${minutes} --throttle ${throttleMs} \\
        ${runFlags} --output-directory '${runDir}/fastbot' -v -v &
    monkey_pid=\$!
    watch_round &
    guard_pid=\$!
    watch_foreground &
    foreground_pid=\$!
    trap 'touch "${runDir}/stop-requested"; stop_round; stop_watchers; exit 130' HUP INT TERM
    wait "\$monkey_pid"
    monkey_status=\$?
    stop_watchers
    trap - HUP INT TERM
    printf '%s\\n' "\$monkey_status" > '${runDir}/exit-code'
) 2>&1 | write_fastbot_log
log_status=\$?
if [ "\$log_status" -eq 0 ] && [ -s '${runDir}/exit-code' ]; then
    printf '\\n%s %s\\n' '${marker} EXIT' "\$(cat '${runDir}/exit-code')"
else
    echo 'Fastbot 日志或退出码写入失败'
fi
events_continuous=0
crash_continuous=0
kill -0 "\$events_pid" 2>/dev/null && events_continuous=1
kill -0 "\$crash_pid" 2>/dev/null && crash_continuous=1
stop_logcat
stop_media
trap - EXIT HUP INT TERM
if [ "\$events_continuous" -eq 1 ] || logcat -d -b events -v threadtime -T "\$start" am_crash:I am_anr:I '*:S' >> '${runDir}/logcat-events.log'; then
    if command -v sort >/dev/null 2>&1; then
        sort -u '${runDir}/logcat-events.log'
    else
        cat '${runDir}/logcat-events.log'
    fi && echo '${marker} LOGCAT_OK'
fi
if [ "\$crash_continuous" -ne 1 ]; then
    logcat -d -b crash -v threadtime -T "\$start" >> '${runDir}/logcat-crash.log' || echo 'crash buffer 取证失败'
fi
grep -E 'AndroidRuntime[[:space:]]*: Process:|DEBUG[[:space:]]*: pid:' '${runDir}/logcat-crash.log' 2>/dev/null || :
[ "\$events_continuous" -eq 1 ] && [ "\$crash_continuous" -eq 1 ] || echo '${marker} LOGCAT_FALLBACK'
${performanceSnapshots ? "snapshot > '${runDir}/performance-after.txt' 2>&1 && echo '${marker} PERF_AFTER'" : ''}
    """

    log.sendStepLog(StepType.INFO, 'Fastbot 开始',
        "Android API=${androidApi}, 场景=${scenario}, 模式=${profile}, 包名=${packageName}, 时长=${minutes}m, throttle=${throttleMs}ms, seed=${seed}\n" +
        "复用模型文件=${preflightLines.contains('MODEL_PRESENT') ? '存在' : '未检出'}, " +
        "APK 字符串文件=${preflightLines.contains('STRINGS_PRESENT') ? '存在' : '未检出'}, 产物=${runDir}")
    log.sendStepLog(StepType.INFO, 'Fastbot 运行参数', vmFlags)
    List<String> runErrors = []
    boolean fastbotInvoked = false
    startedAt = System.nanoTime()
    try {
        try {
            androidStepHandler.getAndroidDriver()?.closeDriver()
        } catch (Exception e) {
            log.sendStepLog(StepType.WARN, '退出 Sonic Driver 会话失败，检查设备端进程', e.toString())
        }
        List<String> releaseOutput = []
        device.executeShellCommand(releaseUia, new FastbotLineReceiver({ releaseOutput << it }), 45L, TimeUnit.SECONDS)
        if (!releaseOutput.contains('UIA_RELEASED')) {
            throw new IllegalStateException("UIAutomator2 未释放：${releaseOutput.join(' ')}")
        }
        log.sendStepLog(StepType.INFO, 'Sonic UIAutomator2 进程已退出', serial)
        fastbotInvoked = true
        if (detachedRunner) {
            log.sendStepLog(StepType.INFO, 'Fastbot 启用独立 ADB 心跳', '心跳请求与日志回读分开执行')
            ScheduledExecutorService heartbeat = startFastbotHeartbeat(device, runDir, marker)
            try {
                runFastbotWithReconnect(device, log, command, runDir, marker, minutes, receiver,
                    { device = it }, { workerFinished })
            } finally {
                heartbeat.shutdownNow()
            }
        } else {
            device.executeShellCommand(command, receiver, 12L, TimeUnit.MINUTES)
        }
    } catch (Exception e) {
        runErrors << "执行中断 ${e.class.simpleName}: ${e.message}"
    } finally {
        try {
            receiver.flush()
        } finally {
            // 失败时先终止本轮设备进程，确认释放 UiAutomation 后再恢复 Sonic Driver。
            boolean wasInterrupted = Thread.interrupted()
            try {
                long reconnectUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(ADB_DRIVER_RESTORE_SECONDS)
                def restoreDevice = null
                String stopCommand = """
${roundProcessHelpers}
touch '${runDir}/stop-requested' && stop_round && echo '${marker} ROUND_RELEASED'
"""
                while (System.nanoTime() < reconnectUntil) {
                    def candidate = AndroidDeviceBridgeTool.getIDeviceByUdId(serial) ?: device
                    if (candidate.getState()?.name() == 'ONLINE') {
                        if (!fastbotInvoked || (exitCode != null && (!detachedRunner || workerFinished))) {
                            restoreDevice = candidate
                            break
                        }
                        List<String> cleanup = []
                        try {
                            candidate.executeShellCommand(stopCommand, new FastbotLineReceiver({ cleanup << it }),
                                6L, TimeUnit.SECONDS)
                            if (cleanup.contains(marker + ' ROUND_RELEASED')) {
                                log.sendStepLog(StepType.INFO, 'Fastbot 已释放本轮设备进程', serial)
                                restoreDevice = candidate
                                break
                            }
                        } catch (InterruptedException e) {
                            throw e
                        } catch (Exception ignored) {
                            // ADB 可能在命令发送期间再次掉线。
                        }
                    }
                    Thread.sleep(1000L)
                }
                if (restoreDevice == null) {
                    throw new IllegalStateException("在 ${ADB_DRIVER_RESTORE_SECONDS} 秒内未确认本轮进程已释放，无法恢复 UIAutomator2。请在设备重新连接后运行释放用例。")
                }
                int port = AndroidDeviceBridgeTool.startUiaServer(restoreDevice)
                androidStepHandler.startAndroidDriver(restoreDevice, port)
            } catch (Exception e) {
                runErrors << "恢复 UIAutomator2 失败 ${e.class.simpleName}: ${e.message}"
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    if (automationConflict) {
        runErrors << "Android UiAutomation 注册冲突：${automationConflict}"
    }
    if (incompatibleRotationApi) {
        runErrors << '设备上的 monkeyq.jar 仍在调用旧版旋转接口。请更新 Agent 上的 monkeyq.jar 并重新运行 fastbot-init.groovy。'
    }
    if (launchFailure) {
        runErrors << launchFailure
    } else if (fastbotInvoked && (exitCode == null || exitCode != 0)) {
        runErrors << (exitCode == null
            ? 'ADB 日志流提前结束，未收到 Fastbot 退出码。'
            : "Fastbot 退出码=${exitCode}")
    }
    if (fastbotInvoked && !launchFailure && ((eventCount != null ? eventCount : (lastEventId ?: 0)) < 1 || coverage == null)) {
        runErrors << '缺少有效事件数或 Activity 覆盖率，请检查 Fastbot 原始日志'
    }
    if (fastbotInvoked && runErrors && (!workerFinished || !logcatOk)) {
        // 日志流提前断开时，设备重新连接后补读已落盘的故障记录。
        replayingEvents = true
        try {
            mediaShell("grep -E 'am_crash|am_anr|AndroidRuntime[[:space:]]*: Process:|DEBUG[[:space:]]*: pid:' " +
                "logcat-events.log logcat-crash.log 2>/dev/null | tail -n 2000").each { recordAndroidIssue(it) }
        } catch (Exception e) {
            log.sendStepLog(StepType.WARN, 'Fastbot 中断后补取故障记录失败', e.class.simpleName)
        }
    }
    if (fastbotInvoked && !logcatOk) {
        log.sendStepLog(StepType.WARN, 'Android 事件日志采集失败', runDir)
    } else if (logcatFallback) {
        log.sendStepLog(StepType.WARN, 'Android 日志持续采集中断，已尝试补取', runDir)
    }

    long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt)
    int crashRecords = findings.values().count { it.kind == 'Crash' }
    int anrRecords = findings.values().count { it.kind == 'ANR' }
    log.sendStepLog(StepType.INFO, 'Fastbot 本轮统计',
        "场景=${scenario}, 模式=${profile}, Fastbot=${fastbotVersion ?: '未检出'}, seed=${seed}, 耗时=${elapsedSeconds}s, " +
        "事件数=${eventCount ?: '未检出'}, 最后事件编号=${lastEventId ?: '未检出'}, " +
        "Activity 覆盖率=${coverage ?: '未检出'}, 目标进程故障记录=${findings.size()}（Crash=${crashRecords}, ANR=${anrRecords}）, " +
        "退出码=${exitCode}, 产物=${runDir}")
    if (totalActivities || exploredActivities) {
        log.sendStepLog(StepType.INFO, 'Fastbot Activity 清单',
            "模式=${profile}, 已探索=${exploredActivities.size()}, 总数=${totalActivities.size()}。" +
            exploredActivities.take(30).join(', ') + "\n完整清单=${runDir}/fastbot.log")
    }
    if (observedActivities || actionCounts) {
        String actions = actionCounts.collect { name, count -> "${name}=${count}" }.join(', ')
        log.sendStepLog(StepType.INFO, 'Fastbot 动作与页面',
            "实时发现 Activity=${observedActivities.size()}，最后新增=${lastDiscoverySecond}s\n动作选择次数 ${actions}")
    }
    if (recovery != null) {
        log.sendStepLog(StepType.INFO, 'Fastbot 卡页干预统计', "模式=${profile}, 干预次数=${recovery.interventions}")
    }
    if (fastbotInvoked && performanceSnapshots) {
        int level = performanceCollected.size() == 2 ? StepType.INFO : StepType.WARN
        log.sendStepLog(level, 'Fastbot 性能快照',
            "已保存 ${performanceCollected.size()}/2 份。目录 ${runDir}，文件 performance-before.txt、performance-after.txt")
    }
    if (compatibilityWarnings) {
        log.sendStepLog(StepType.WARN, 'Fastbot Android 接口兼容性', compatibilityWarnings.join('\n'))
    }
    Map fallback = [:]
    if (fastbotInvoked && (runErrors || findings.values().any { !it.media } ||
        summarizedCrashes > crashRecords || summarizedAnrs > anrRecords)) {
        captureIssue(fallback, 'round-end')
    }
    Map links = [:]
    def publish = { Map issue ->
        List data = []
        issue.media?.each { String name ->
            boolean image = name.endsWith('.png')
            if (!links.containsKey(name)) {
                File tmp = null
                try {
                    tmp = File.createTempFile('fastbot-', image ? '.png' : '.mp4')
                    device.pullFile("${runDir}/${name}", tmp.absolutePath)
                    if (!tmp.length()) throw new IOException('文件为空')
                    String url = image ?
                        org.cloud.sonic.agent.tools.file.UploadTools.upload(tmp, 'imageFiles') :
                        org.cloud.sonic.agent.tools.file.UploadTools.uploadPatchRecord(tmp)
                    if (!url || url.endsWith('/null') || !(url ==~ /https?:\/\/[^\s"<>']+/)) throw new IOException('上传未返回链接')
                    String src = escapeReportText(url)
                    String label = image ? (name.contains('-before-') ? '近期画面' : '现场截图') : '录屏'
                    String anchor = '<a target="_blank" rel="noopener noreferrer" href="' + src + '">' +
                        label + ' ' + name + '</a>'
                    links[name] = anchor + '<br>' + (image ?
                        '<a target="_blank" rel="noopener noreferrer" href="' + src + '"><img loading="lazy" style="max-width:100%;max-height:240px" src="' + src + '"></a>' :
                        '<video controls preload="none" style="max-width:100%;max-height:420px" src="' + src + '"></video>')
                } catch (Exception e) {
                    links[name] = "读取或上传失败 (${e.class.simpleName})，设备路径 ${runDir}/${name}"
                } finally {
                    tmp?.delete()
                }
            }
            data << links[name]
        }
        if (!issue.media?.any { it.endsWith('.png') && !it.contains('-before-') }) data << "截图不可用 ${issue.captureError ?: ''}"
        if (!issue.media?.any { it.endsWith('.mp4') }) data << "录屏不可用，before 序号从大到小为近期采样画面，检查 ${runDir}/video.log"
        data.join('\n')
    }
    if (fallback && !runErrors) {
        log.sendStepLog(StepType.WARN, 'Fastbot 轮次结束画面（仅供参考）', publish(fallback))
    }
    if (fastbotInvoked && exitCode != null) {
        try {
            mediaShell('''rm -f frame-*.png frames
                n=$(cat segment 2>/dev/null || echo 0)
                for i in $((n-1)) "$n"; do
                    if [ "$i" -gt 0 ] && [ ! -f "keep-$i" ]; then rm -f "clip-$i.mp4"; fi
                done''')
        } catch (Exception ignored) {
            log.sendStepLog(StepType.WARN, 'Fastbot 临时录屏清理失败', runDir)
        }
    }
    findings.values().each { issue ->
        String context = "模式=${profile}, seed=${seed}, event=${issue.event ?: '未知'}, Activity=${issue.activity ?: '未知'}, 产物=${runDir}"
        List detail = [issue.header, issue.detail, issue.reason, context] + issue.frames
        if (issue.kind == 'Crash' && issue.pid ==~ /\d+/) {
            try {
                String crashFilter = "grep -E '^[^[:space:]]+[[:space:]]+[^[:space:]]+[[:space:]]+${issue.pid}[[:space:]]' logcat-crash.log"
                def crashLines = mediaShell(crashFilter).takeRight(80).collect { it.take(500) }
                if (crashLines) detail.addAll(['Android Crash 日志'] + crashLines)
            } catch (Exception e) {
                detail << "Android Crash 日志读取失败 ${e.class.simpleName}"
            }
        }
        String media = issue.media != null ? publish(issue) : '仅有事后日志，参见轮次结束画面'
        log.sendStepLog(StepType.ERROR, "Fastbot ${issue.kind}",
            escapeReportText(detail.findAll { it }.join('\n')) + '\n' + media)
    }
    if (issueSummary) {
        log.sendStepLog(StepType.INFO, 'Fastbot 原始故障计数', escapeReportText(issueSummary.take(700)))
    }
    if (runErrors) {
        log.sendStepLog(StepType.WARN, 'Fastbot 运行异常', escapeReportText((runErrors + tail).join('\n')) + (fallback ? '\n轮次结束画面（仅供参考）\n' + publish(fallback) : ''))
    }
    return [
        completed: runErrors.isEmpty(), appFailed: !findings.isEmpty(), runErrors: runErrors,
        totalActivities: totalActivities,
        exploredActivities: exploredActivities, coverage: coverage, eventCount: eventCount,
        crashRecords: crashRecords, anrRecords: anrRecords,
        logcatOk: logcatOk, seed: seed, runDir: runDir
    ]
}

if (!(profile in ['both', 'explore', 'stress'])) {
    reportFastbotAbnormal('profile 只能设置为 both、explore 或 stress')
    return null
}
if (!(packageName ==~ /[A-Za-z_\d]+(?:\.[A-Za-z_\d]+)+/)) {
    reportFastbotAbnormal('请在 Sonic 项目全局参数 AndroidTestApk 中填写有效的 Android 应用包名')
    return null
}
if (minutes < 1 || seed < 1 || stuckPageSeconds < 0 || (throttleOverrideMs != null && throttleOverrideMs < 1)) {
    reportFastbotAbnormal('请检查运行分钟数、throttle、seed 和卡页检测秒数')
    return null
}
if (profile == 'both' && (stressMinutes < 1 || stressMinutes >= minutes)) {
    reportFastbotAbnormal('both 模式的 stressMinutes 需大于 0 且小于总时长 minutes')
    return null
}
if ([exploreEntryUri, stressEntryUri].any { it && !(it ==~ /[A-Za-z][A-Za-z0-9+.-]*:\/\/\S+/) }) {
    reportFastbotAbnormal('Fastbot 入口深链必须是形如 scheme://path 的完整 URI，或留空')
    return null
}

String agentMonkeySha256 = null
try {
    if (agentMonkeyJar.isFile() && agentMonkeyJar.canRead()) {
        agentMonkeySha256 = MessageDigest.getInstance('SHA-256').digest(agentMonkeyJar.bytes).encodeHex().toString()
    }
} catch (IOException error) {
    reportFastbotAbnormal("无法读取 Agent 上的 monkeyq.jar：${error.message}")
    return null
}
Map settings = [
    packageName: packageName, scenario: scenario, throttleOverrideMs: throttleOverrideMs,
    bugreport: bugreport, performanceSnapshots: performanceSnapshots, requireXPathActions: requireXPathActions,
    stuckPageSeconds: stuckPageSeconds, exploreEntryUri: exploreEntryUri, stressEntryUri: stressEntryUri,
    agentMonkeySha256: agentMonkeySha256
]
long nextSeed = seed == Long.MAX_VALUE ? 1L : seed + 1L
List<Map> rounds = profile == 'both'
    ? [[profile: 'explore', minutes: minutes - stressMinutes, seed: seed], [profile: 'stress', minutes: stressMinutes, seed: nextSeed]]
    : [[profile: profile, minutes: minutes, seed: seed]]
def log = androidStepHandler.log
List<Map> results = []
List<String> appFailures = []
List<String> taskErrors = []
log.sendStepLog(StepType.INFO, 'Fastbot 轮次计划', rounds.collect { "${it.profile} ${it.minutes} 分钟" }.join('，'))
for (Map round : rounds) {
    Map result
    try {
        result = runFastbotRound(settings, round.profile, round.minutes, round.seed)
    } catch (Exception error) {
        taskErrors << "${round.profile} 运行异常：${error.message}"
        log.sendStepLog(StepType.WARN, 'Fastbot 运行异常', escapeReportText(taskErrors.last()))
        break
    }
    result.profile = round.profile
    results << result
    String context = "${round.profile}，seed=${result.seed}，产物=${result.runDir}"
    if (result.appFailed) {
        appFailures << "${context}，目标 App Crash=${result.crashRecords}，ANR=${result.anrRecords}"
    }
    if (result.runErrors) {
        taskErrors << "${context}，${result.runErrors.join('，')}"
    }
    // 应用故障仍记录为任务失败。设备或 Driver 异常时停止后续轮次。
    if (!result.completed) {
        break
    }
}

if (profile == 'both') {
    List<String> summary = rounds.collect { round ->
        Map result = results.find { it.profile == round.profile }
        if (result == null) {
            return "${round.profile} 未完成，详见运行日志"
        }
        return "${round.profile} ${result.completed ? '完成' : '运行异常'}，Activity 覆盖率=${result.coverage ?: '未检出'}，" +
            "事件数=${result.eventCount ?: '未检出'}，Crash=${result.crashRecords}，ANR=${result.anrRecords}，" +
            "Android 事件日志=${result.logcatOk ? '已采集' : '缺失'}，seed=${result.seed}，产物=${result.runDir}"
    }
    if (results.size() == rounds.size() && results.every { it.completed && it.totalActivities && it.totalActivities.containsAll(it.exploredActivities) }
        && results[0].totalActivities == results[1].totalActivities) {
        Set<String> combined = new LinkedHashSet<>(results[0].exploredActivities)
        combined.addAll(results[1].exploredActivities)
        int total = results[0].totalActivities.size()
        int stressOnly = combined.size() - results[0].exploredActivities.size()
        String unionCoverage = String.format(Locale.ROOT, '%.2f%%', combined.size() * 100.0 / total)
        summary << "Activity 去重覆盖 ${combined.size()}/${total}（${unionCoverage}），stress 新增 ${stressOnly} 个"
    } else {
        summary << '双轮去重覆盖率未计算。请核对两轮完成状态和 Activity 清单。'
    }
    log.sendStepLog(StepType.INFO, 'Fastbot 任务汇总', summary.join('\n'))
}
if (taskErrors) {
    reportFastbotAbnormal(taskErrors.join('\n'))
}
if (appFailures) {
    throw new IllegalStateException(appFailures.join('；'))
}
return null
