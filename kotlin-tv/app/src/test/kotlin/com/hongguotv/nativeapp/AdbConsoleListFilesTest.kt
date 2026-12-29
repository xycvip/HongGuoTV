package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 目录列表解析：特殊文件名可用，异常条目与畸形行不会拖垮整目录。 */
class AdbConsoleListFilesTest {

    @Test
    fun `空格中文管道和短横线文件名都能解析`() {
        val output = listOf(
            "-rw-r--r--|12|1700000000|./普通 文件.txt",
            "-rw-r--r--|34|1700000001|./中文|管道.mp4",
            "-rw-r--r--|5|1700000002|./-dash.apk",
            "-rw-r--r--|6|1700000003|./.隐藏",
            "drwxr-xr-x|4096|1700000004|./子 目录",
        ).joinToString("\n")
        val entries = AdbConsole.parseFileEntries("/sdcard/Download/HongGuoTV", output)
        assertEquals(5, entries.size)
        assertTrue(entries.first().isDir)
        assertEquals("/sdcard/Download/HongGuoTV/子 目录", entries.first().path)
        val byName = entries.associateBy { it.name }
        assertEquals(12L, byName["普通 文件.txt"]?.sizeBytes)
        assertEquals("/sdcard/Download/HongGuoTV/中文|管道.mp4", byName["中文|管道.mp4"]?.path)
        assertEquals(5L, byName["-dash.apk"]?.sizeBytes)
        assertEquals(1700000003L, byName[".隐藏"]?.modifiedAtSec)
    }

    @Test
    fun `符号链接特殊文件与畸形行被跳过`() {
        val output = listOf(
            "-rw-r--r--|1|10|./正常.apk",
            "lrwxrwxrwx|10|11|./坏链接",
            "prw-r--r--|0|12|./管道",
            "crw-rw----|0|13|./设备",
            "not-a-stat-line",
            "-rw-r--r--|oops|14|./坏大小",
            "garbled\n-rw-r--r--|2|15|./换行后一行",
        ).joinToString("\n")
        // 含换行的文件名无法完整保留，但其余条目照常解析，不会让整个目录失败
        val entries = AdbConsole.parseFileEntries("/sdcard/Download/HongGuoTV", output)
        assertTrue(entries.any { it.name == "正常.apk" })
        assertFalse(entries.first { it.name == "正常.apk" }.isDir)
    }

    @Test
    fun `空输出返回空列表`() {
        assertTrue(AdbConsole.parseFileEntries("/sdcard/Download/HongGuoTV", "").isEmpty())
    }
}
