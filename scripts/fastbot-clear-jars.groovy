import java.nio.file.Files
import java.util.concurrent.TimeUnit

// 在 Sonic 的 Android 自定义脚本步骤中选择 Groovy，单独运行此脚本。
String adb = '/Users/luozi/Sonic/agent/sonic-agent-v2.7.2-macosx_arm64/plugins/adb'
List<String> targets = [
    '/sdcard/monkeyq.jar',
    '/sdcard/fastbot-thirdpart.jar',
    '/sdcard/framework.jar'
]

String serial = androidStepHandler.iDevice?.serialNumber
if (!serial) {
    throw new IllegalStateException('Sonic 当前没有选中 Android 设备')
}
File adbFile = new File(adb)
if (!adbFile.isFile() || !adbFile.canExecute()) {
    throw new IllegalStateException("Agent 无法执行指定的 ADB：${adb}")
}

String targetArgs = targets.collect { "'${it}'" }.join(' ')
String successMarker = 'FASTBOT_JARS_ABSENT'
String shellCommand = """
set -e
rm -f ${targetArgs}
for target in ${targetArgs}; do
    if [ -e "\$target" ] || [ -L "\$target" ]; then
        printf '%s\\n' "删除后仍存在：\$target" >&2
        exit 1
    fi
done
printf '%s\\n' '${successMarker}'
""".stripIndent()

File outputFile = Files.createTempFile('sonic-fastbot-clear-', '.log').toFile()
Process process = null
try {
    process = new ProcessBuilder(adb, '-s', serial, 'shell', shellCommand)
        .redirectErrorStream(true)
        .redirectOutput(outputFile)
        .start()
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("设备 ${serial} 清理 JAR 超时（30 秒）")
    }
    String output = outputFile.getText('UTF-8').trim()
    if (process.exitValue() != 0 || !output.readLines().contains(successMarker)) {
        throw new IllegalStateException("设备 ${serial} 未通过清理校验（ADB 退出码 ${process.exitValue()}）：${output}")
    }
    return "设备 ${serial} 已确认三个 JAR 均不存在。${targets.join('、')}"
} finally {
    if (process?.isAlive()) {
        process.destroyForcibly()
    }
    outputFile.delete()
}
