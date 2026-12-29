// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCommandSafetyTest {

    @Test fun readOnlyAndCommonCommandsAreAllowed() {
        listOf(
            "getprop ro.build.version.release",
            "pm list packages -3",
            "dumpsys activity activities",
            "am force-stop com.x.hongguotv",
            "pm enable com.x.hongguotv",
            "echo hello && logcat -d -t 50",
            "settings get system screen_brightness",
            "ls -l /sdcard/Download",
            "screencap -p /data/local/tmp/a.png",
        ).forEach { assertNull("不应误拦：$it", AdbCommandSafety.riskyReason(it)) }
    }

    @Test fun destructiveCommandsAreFlagged() {
        mapOf(
            "rm -rf /sdcard/Download/foo" to "删除文件/目录",
            "rm /data/local/tmp/a.png" to "删除文件/目录",
            "dd if=/dev/zero of=/dev/block/mmcblk0" to "擦除或覆盖存储",
            "pm clear com.x.hongguotv" to "停用/卸载应用或清除应用数据",
            "pm uninstall --user 0 com.x.hongguotv" to "停用/卸载应用或清除应用数据",
            "pm disable-user --user 0 com.x.hongguotv" to "停用/卸载应用或清除应用数据",
            "settings put global adb_enabled 0" to "修改系统设置、分区挂载或权限",
            "setprop persist.sys.locale zh-CN" to "修改系统设置、分区挂载或权限",
            "mount -o remount,rw /system" to "修改系统设置、分区挂载或权限",
            "chmod 777 /system/bin/app_process" to "修改系统设置、分区挂载或权限",
            "echo x > /proc/sys/kernel/panic" to "覆盖系统或数据分区",
            "reboot recovery" to "刷机或引导模式操作",
        ).forEach { (cmd, expected) ->
            assertTrue("应命中 $expected：$cmd", AdbCommandSafety.riskyReason(cmd)?.contains(expected) == true)
        }
    }

    @Test fun chainedSegmentsCannotBypassCheck() {
        assertTrue(AdbCommandSafety.riskyReason("echo ok; RM -RF /sdcard/Download") != null)
        assertTrue(AdbCommandSafety.riskyReason("getprop build.version | PM CLEAR com.demo") != null)
        assertTrue(AdbCommandSafety.riskyReason("adb shell rm -f /data/local/tmp/x") != null)
        assertTrue(AdbCommandSafety.riskyReason("dumpsys power\nsettings delete global wifi_on") != null)
    }

    @Test fun destructiveFindTruncateAndObscuredCommandsAreFlagged() {
        listOf(
            "find /sdcard -delete",
            "find /sdcard -name '*.tmp' -exec rm -f {} +",
            "truncate -s 0 /data/local/tmp/a.apk",
            "r\\m -rf /sdcard/Download",
            "\"rm\" -rf /sdcard/Download",
            "/system/bin/rm /sdcard/a.txt",
            "mkfs.ext4 /dev/block/mmcblk0p1",
            "format /data",
            "echo x >> /proc/sys/kernel/panic",
            "am broadcast -a android.intent.action.MASTER_CLEAR",
        ).forEach { assertTrue("应拦截危险命令：$it", AdbCommandSafety.riskyReason(it) != null) }
    }

    @Test fun dynamicConstructsAndBypassesRequireConfirmation() {
        listOf(
            "echo ok && \$(rm -rf /sdcard)",
            "echo `rm -rf /sdcard`",
            "sh -c 'rm -rf /sdcard'",
            "bash -c \"truncate -s 0 /sdcard/a\"",
            "su -c 'rm -rf /'",
            "eval \"rm -rf /sdcard\"",
            "env sh -c 'dd if=/dev/zero of=/dev/block/mmcblk0'",
            "getprop | sh",
            "X=rm; \$X -rf /sdcard",
            "\${RM} -rf /sdcard",
            "echo \${IFS}hello",
            "echo 'unclosed quote; rm -rf /",
        ).forEach { assertTrue("绕过形式必须保守确认：$it", AdbCommandSafety.riskyReason(it) != null) }
    }

    @Test fun normalReadOnlyAndFileOperationsAreNotFalsePositives() {
        listOf(
            "find /sdcard/Download -name '*.apk'",
            "cat /sdcard/Download/a.txt",
            "cp /sdcard/a.apk /data/local/tmp/a.apk",
            "am start -n com.x.hongguotv/.MainActivity",
            "echo \"rm -rf /\"",
            "echo 'hello; rm -rf /'",
            "getprop | grep ro.build",
            "env",
            "echo \$PATH",
            "dumpsys package com.x.hongguotv",
        ).forEach { assertNull("不应误拦正常命令：$it", AdbCommandSafety.riskyReason(it)) }
    }

    @Test fun busyboxAndToyboxWrappedShellScriptsAreRecursivelyAnalyzed() {
        listOf(
            "busybox sh -c 'rm -rf /sdcard/Download'",
            "toybox sh -c 'truncate -s 0 /data/local/tmp/a'",
            "busybox ash -c \"pm clear com.x.hongguotv\"",
            "/system/bin/toybox sh -c 'find /sdcard -delete'",
            "busybox timeout 5 sh -c 'dd if=/dev/zero of=/dev/block/mmcblk0'",
            "toybox env VAR=1 sh -c 'chmod 777 /system/bin/app_process'",
            "busybox sh -c 'echo ok; sh -c \"rm -rf /\"'",
            "busybox sh /sdcard/install.sh",
        ).forEach { assertTrue("包装器内危险命令必须识别：$it", AdbCommandSafety.riskyReason(it) != null) }
    }

    @Test fun envCommandTimeoutNiceNohupWrappersAreUnwrapped() {
        listOf(
            "env sh -c 'rm -rf /sdcard'",
            "env -i VAR=1 sh -c 'truncate -s 0 /sdcard/a'",
            "command sh -c 'pm uninstall com.demo'",
            "timeout 10 rm -rf /sdcard/Download",
            "timeout -k 2 10 busybox sh -c 'rm -f /data/local/tmp/x'",
            "nice -n 10 nohup rm -rf /sdcard/tmp",
            "nohup setsid sh -c 'dd if=/dev/zero of=/dev/block/mmcblk0'",
            "su 0 rm -rf /data/data/com.demo",
            "su -c 'rm -rf /sdcard'",
            "echo ok && timeout 3 sh -c 'find /sdcard -delete'",
        ).forEach { assertTrue("包装器绕过必须识别：$it", AdbCommandSafety.riskyReason(it) != null) }
    }

    @Test fun dynamicAndVariableObfuscationThroughWrappersRequiresConfirmation() {
        listOf(
            "env \$CMD -rf /sdcard",
            "timeout 5 \${RM} -rf /sdcard",
            "busybox sh -c \"\$CMD -rf /sdcard\"",
            "toybox sh -c 'echo \$(rm -rf /sdcard)'",
            "env sh -c 'x=rm; \$x -rf /sdcard'",
            "sh -c 'busybox sh -c \"truncate -s 0 /sdcard/a\"'",
            "timeout 5 sh -c 'unclosed quote; rm -rf /'",
        ).forEach { assertTrue("动态混淆必须保守二次确认：$it", AdbCommandSafety.riskyReason(it) != null) }
    }

    @Test fun readOnlyQueriesThroughWrappersAreNotFalsePositives() {
        listOf(
            "timeout 10 getprop ro.build.version.release",
            "nice -n 5 dumpsys activity activities",
            "busybox cat /sdcard/Download/a.txt",
            "toybox ls -l /sdcard/Download",
            "env",
            "command -v pm",
            "nohup logcat -d -t 20",
            "busybox sh -c 'getprop ro.build.version.release'",
            "timeout 3 sh -c 'echo hello && pm list packages -3'",
        ).forEach { assertNull("不应误拦包装后的只读查询：$it", AdbCommandSafety.riskyReason(it)) }
    }
}
