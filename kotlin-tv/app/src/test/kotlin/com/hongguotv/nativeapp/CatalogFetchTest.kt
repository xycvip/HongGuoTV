package com.hongguotv.nativeapp

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.ContentType
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/** 仅用于本地预览素材抓取：依赖外网与本地预览目录，不作为 CI 单元测试。 */
@Ignore("本地预览素材抓取依赖外网，不属于自动化单元测试")
class CatalogFetchTest {
    @Test
    fun fetchPosters() {
        val repo = ContentRepository()
        val out = File("/workspace/preview/posters").apply { mkdirs() }
        val rows = mutableListOf<String>()
        ContentType.entries.forEach { type ->
            // 三类内容统一走发现流（home），AI 不再借用榜单接口。
            val page = runCatching { repo.home(1, type) }.getOrNull() ?: return@forEach
            page.items.take(18).forEach { item ->
                rows += "${item.id}\t${item.title}\t${item.cover}\t${item.badge}\t${item.tags}"
            }
        }
        File("/workspace/preview/series.tsv").writeText(rows.joinToString("\n"))
        rows.take(30).forEachIndexed { index, row ->
            val cover = row.split("\t").getOrNull(2).orEmpty()
            if (!cover.startsWith("http")) return@forEachIndexed
            val target = File(out, "p$index.jpg")
            if (target.exists()) return@forEachIndexed
            runCatching {
                java.net.URL(cover).openStream().use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output, 64 * 1024) }
                }
            }
        }
        println("Fetched ${rows.size} series, ${out.listFiles()?.size ?: 0} posters")
    }
}
