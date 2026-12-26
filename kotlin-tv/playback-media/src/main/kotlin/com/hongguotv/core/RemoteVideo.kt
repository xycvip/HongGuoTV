// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

/** 脚本未返回 referer 时的兜底值，保持改动前行为。 */
private const val DEFAULT_REFERER = "https://novel.snssdk.com/"

/** One playback stream. No listening socket or local HTTP service.
 *  Reads are served from an in-memory chunk cache keyed by absolute offset. A daemon
 *  read-ahead thread keeps [aheadBytes] of upcoming chunks downloading in the background,
 *  so playback almost never waits on a network round trip. The reader path and the
 *  read-ahead thread may fetch different chunks in parallel; the same chunk is deduplicated. */
class RemoteVideo(
    private val http: OkHttpClient,
    val info: StreamInfo,
    private val chunkBytes: Int = 512*1024,
    /** 首块短读上限：只取 moov/首帧所需，避免预渲染/冷起播时为一个 2MB 整块等满带宽。 */
    private val firstChunkBytes: Int = minOf(chunkBytes, 512*1024),
    /**
     * 首帧前的小块粒度：首块之后到 [earlyLimitBytes] 之前按这个小块分段请求，
     * 避免解码器只差几十 KB 就能出第 0 帧时，却被迫等完整个 512KB 后续块
     * （弱网 512KB 单块要 5~20s，日志里首块完成后首帧还要再等 6.9s 正是这个原因）。
     * 小块区上限独立限制，避免 64KB 粒度铺满 1MB 变成十几次 Range 请求反噬首帧。
     */
    private val earlyChunkBytes: Int = 64 * 1024,
    /** 小块区上限：默认 512KB（64KB 粒度最多约 7 次小块续取），之后回到整块；须与块边界对齐。 */
    private val earlyLimitBytes: Long = 512L * 1024L,
    aheadBytes: Long = 8*1024*1024L,
    /** 离线播放：本地已解密的明文 MP4。非空时所有 range 读取走本地文件，不联网。 */
    private val localFile: File? = null,
): Closeable {
    private var aheadBytes: Long = aheadBytes
    @Volatile private var closed=false
    /** close 幂等：会话释放/切集/取消任务等多条清理路径可能重复关闭同一条流。 */
    private val closeGuard = AtomicBoolean(false)
    /** 后台预读暂停开关：流被暂停/存入已播池/切走后停读，避免多个 8~32MB 预读同时吃满带宽。 */
    @Volatile private var aheadPaused=false
    /** 正在进行的预读请求；pauseAhead 时立即取消，不等它下完一整个 512KB。 */
    @Volatile private var aheadCall: Call? = null
    private val calls=mutableSetOf<Call>()
    @Volatile private var localRaf: RandomAccessFile? = null
    /** 视频轨道显示宽高，来自 MP4 tkhd（与 ExoPlayer 上报同源）。prepare() 之后才可用，懒解析一次。 */
    private var parsedSize: Pair<Int,Int>? = null
    @get:Synchronized val videoSize: Pair<Int,Int> get() {
        parsedSize?.let { return it }
        if (!::prepared.isInitialized) return 0 to 0
        val size = runCatching { MediaCrypto.videoSize(prepared.header) }.getOrDefault(0 to 0)
        parsedSize = size
        return size
    }
    data class Range(val bytes: ByteArray,val total: Long)
    @Volatile var total: Long=0; private set
    private lateinit var prepared: MediaCrypto.Prepared

    /** Number of CENC samples prepared for the current media resource. */
    val preparedSampleCount: Int get() = if (::prepared.isInitialized) prepared.samples.size else 0
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock=Object()
    private val cache=HashMap<Long,ByteArray>()
    private var fetchingRead=-1L
    private var fetchingAhead=-1L
    // Failed prefetch offsets are skipped by the worker; the foreground reader can retry them.
    private val aheadFailed=mutableSetOf<Long>()
    private val aheadAttempts=HashMap<Long,Int>()
    private var lastRead=0L
    private var aheadThread: Thread?=null
    private var hitChunks=0
    private var missChunks=0
    private var readerChunks=0
    private var aheadChunks=0
    private var fetchedBytes=0L
    /** Playback-side counters. Pure JVM module: the app logs this, core never touches android.util.Log. */
    data class Stats(val readerChunks:Int,val aheadChunks:Int,val cacheHits:Int,val cacheMisses:Int,val fetchedBytes:Long) {
        val aheadShare: Int get() { val all=readerChunks+aheadChunks; return if(all==0) 0 else aheadChunks*100/all }
        override fun toString()="$readerChunks reader / $aheadChunks ahead chunks, hit=$cacheHits miss=$cacheMisses, aheadShare=$aheadShare%, fetched=${fetchedBytes/1048576}MB"
    }
    /**
     * 最近一次真实网络分段下载的实测吞吐（bps）与时间戳（epoch ms），供弱网判定使用。
     * 本地缓存/离线文件不更新；第一条请求包含建连/TLS 握手，不采样避免低估带宽。
     */
    @Volatile var lastDownloadBps: Long = 0L; private set
    @Volatile var lastDownloadBytes: Int = 0; private set
    @Volatile var lastDownloadAtMs: Long = 0L; private set
    private val downloadSampleArmed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun recordDownloadSample(bytes: Int, elapsedNs: Long) {
        if (bytes < 32 * 1024 || elapsedNs <= 0L) return
        // 第一条请求包含建连/TLS 握手，跳过避免把强网首块误判成弱网。
        if (!downloadSampleArmed.getAndSet(true)) return
        // 异常时间戳（时钟精度/本地回环/缓存命中）会算出失真高带宽，丢弃不加样本。
        if (elapsedNs < MIN_SAMPLE_ELAPSED_NS) return
        val bps = (bytes.toLong() * 8_000_000_000L) / elapsedNs
        if (bps <= 0L || bps > MAX_SAMPLE_BANDWIDTH_BPS) return
        lastDownloadBps = bps
        lastDownloadBytes = bytes
        lastDownloadAtMs = System.currentTimeMillis()
    }
    fun stats(): Stats = synchronized(lock) { Stats(readerChunks,aheadChunks,hitChunks,missChunks,fetchedBytes) }

    private fun range(start: Long,end: Long,maxAttempts: Int = 3, trackAsAhead: Boolean = false): Range {
        if(closed) throw IOException("播放请求已取消")
        require(start>=0 && end>=start && end-start<8*1024*1024)
        val local = localFile
        if (local != null) {
            synchronized(calls) {
                if (closed) throw IOException("播放请求已取消")
                if (localRaf == null) localRaf = RandomAccessFile(local, "r")
            }
            val raf = localRaf ?: throw IOException("本地缓存文件无法打开")
            val full = local.length()
            val last = minOf(end, full - 1)
            if (last < start) throw IOException("本地缓存文件读取范围无效")
            val size = (last - start + 1).toInt()
            val bytes = ByteArray(size)
            synchronized(raf) {
                raf.seek(start)
                raf.readFully(bytes)
            }
            return Range(bytes, full)
        }
        val builder=Request.Builder().url(info.url)
            .header("User-Agent", info.headers["User-Agent"] ?: info.headers["user-agent"] ?: VendorConstants.VIDEO_UA)
            .header("Referer", info.referer?.takeIf { it.isNotBlank() } ?: DEFAULT_REFERER)
            .header("Range","bytes=$start-$end").header("Accept-Encoding","identity")
        // 脚本返回的额外请求头（签名/防抖相关）逐条透传，同名不覆盖上面四个关键头。
        for ((k, v) in info.headers) {
            if (k.equals("User-Agent", true) || k.equals("Referer", true) ||
                k.equals("Range", true) || k.equals("Accept-Encoding", true)) continue
            builder.header(k, v)
        }
        val request=builder.build()
        return NetworkRetry.execute(request, maxAttempts) {
            val attemptStartedNs=System.nanoTime()
            val call=http.newCall(request)
            if (trackAsAhead) {
                // 先登记再复核暂停标记，与 pauseAhead 互斥：
                // 要么暂停先到、这里直接放弃，要么这里登记后暂停能取消掉在途预读。
                aheadCall = call
                synchronized(lock) {
                    if (aheadPaused || closed) {
                        aheadCall = null
                        throw IOException("预读已暂停")
                    }
                }
            }
            synchronized(calls) { if(closed) throw IOException("播放请求已取消"); calls+=call }
            try {
                RequestScope.execute(call) { response ->
                    if(response.code!=206) throw HttpStatusException(
                        response.code,response.header("Retry-After"),
                        "视频服务器不支持分段读取（HTTP ${response.code}）"
                    )
                    val match=Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(response.header("Content-Range").orEmpty()) ?: throw IOException("视频分段响应异常")
                    val (begin,finish,size)=match.destructured
                    val full=size.toLong(); val last=minOf(end,full-1)
                    if(begin.toLong()!=start || finish.toLong()!=last || full<=0) throw IOException("视频分段范围不匹配")
                    if(total!=0L && full!=total) throw IOException("视频资源已变化，请重试")
                    val n=(last-start+1).toInt(); val body=response.body ?: throw IOException("视频分段为空")
                    val bytes=body.source().readByteArray(n.toLong())
                    if(bytes.size!=n) throw java.io.EOFException("视频分段长度不完整：期望 ${n} 字节，实际 ${bytes.size} 字节")
                    recordDownloadSample(bytes.size,System.nanoTime()-attemptStartedNs)
                    Range(bytes,full)
                }
            } finally {
                if (trackAsAhead) aheadCall = null
                synchronized(calls) { calls-=call }
            }
        }
    }
    /**
     * 首块从 0 起只覆盖 [0, firstChunkBytes)；首帧区（< [earlyLimitBytes]）按 [earlyChunkBytes]
     * 细粒度分段，让解码器拿到第 0 帧所需的那几十 KB 就立刻开工，而不是等 512KB 整块；
     * 超过首帧区后仍按 512KB 对齐，保持长播/预读的请求效率不变。
     */
    private fun chunkStartAt(offset: Long): Long {
        if (offset < firstChunkBytes) return 0L
        if (offset < earlyLimitBytes) {
            val rel = offset - firstChunkBytes
            return firstChunkBytes + (rel / earlyChunkBytes) * earlyChunkBytes
        }
        val aligned = offset - offset % chunkBytes
        return if (aligned == 0L && firstChunkBytes < chunkBytes) firstChunkBytes.toLong() else aligned
    }
    private fun nextChunkStart(start: Long): Long {
        if (start == 0L && firstChunkBytes < chunkBytes) return firstChunkBytes.toLong()
        if (start >= firstChunkBytes && start < earlyLimitBytes) return start + earlyChunkBytes
        return start + chunkBytes
    }
    private fun fetchChunk(start: Long,maxAttempts: Int = 3,trackAsAhead: Boolean = false): Range {
        val size = when {
            start == 0L -> firstChunkBytes.toLong()
            start >= firstChunkBytes && start < earlyLimitBytes -> earlyChunkBytes.toLong()
            else -> chunkBytes.toLong()
        }
        val requestedEnd=if(start>Long.MAX_VALUE-size) Long.MAX_VALUE else start+size
        val end=if(total>0) minOf(total,requestedEnd)-1 else requestedEnd-1
        return range(start,end,maxAttempts,trackAsAhead)
    }
    private fun inFlightLocked(start: Long)=fetchingRead==start || fetchingAhead==start
    /** Fetch one chunk into the cache from the reader path; waits out an in-flight duplicate. */
    private fun readChunk(start: Long) {
        synchronized(lock) {
            if(closed) throw IOException("播放请求已取消")
            try { while(!closed && inFlightLocked(start) && !cache.containsKey(start)) lock.wait(500) }
            catch(e: InterruptedException) { throw IOException("播放请求已取消") }
            if(closed) throw IOException("播放请求已取消")
            if(cache.containsKey(start)) return
            fetchingRead=start
        }
        try {
            val chunk=fetchChunk(start)
            synchronized(lock) { if(total==0L) total=chunk.total; if(!closed) cache[start]=chunk.bytes; aheadFailed.remove(start); aheadAttempts.remove(start); fetchingRead=-1L; readerChunks++; fetchedBytes+=chunk.bytes.size; lock.notifyAll() }
        } catch(e: Throwable) {
            synchronized(lock) { fetchingRead=-1L; lock.notifyAll() }
            throw e
        }
    }
    private fun cached(k: Long)=synchronized(lock) { cache.containsKey(k) }
    /** Chunk bytes from cache. A concurrent eviction (backward seek while read-ahead advances) may drop a
     *  chunk between planning and assembly, so re-fetch instead of trusting the map. */
    private fun chunkOrFetch(k: Long): ByteArray {
        synchronized(lock) { cache[k] }?.let { return it }
        readChunk(k)
        return synchronized(lock) { cache[k] } ?: throw IOException("视频缓存块丢失")
    }
    @Synchronized fun prepare(): RemoteVideo {
        if(::prepared.isInitialized) return this
        readChunk(0L)
        if (info.requireOoiUaMp4Validation) {
            val boxes = scanTopLevelBoxes()
            if (boxes.firstOrNull()?.type != "ftyp") throw IOException("MP4 缺少 ftyp 文件头")
            val moovBoxes = boxes.filter { it.type == "moov" }
            if (moovBoxes.size != 1) throw IOException("MP4 moov 索引缺失或重复")
            val moov = moovBoxes.single()
            val moovBytes = readRange(moov.start, moov.end - moov.start)
            val playbackKey = info.key
            prepared = MediaCrypto.prepare(moovBytes, playbackKey, true, moov.start)
                .copy(topLevelPsshOffsets = boxes.filter { it.type == "pssh" }.map { it.start + 4 })
            if (prepared.samples.any { it.start < 0 || it.end > total || it.end <= it.start }) {
                throw IOException("视频样本超出资源大小")
            }
            val mdatRanges = boxes.filter { it.type == "mdat" }.map { it.payloadStart to it.end }
            if (mdatRanges.isEmpty()) throw IOException("MP4 缺少 mdat 数据区间")
            for (sample in prepared.samples) {
                if (mdatRanges.none { sample.start >= it.first && sample.end <= it.second }) {
                    throw IOException("CENC 样本不在 mdat 数据区间内")
                }
            }
            if (playbackKey != null) {
                MediaCrypto.verifyVideoIv(prepared, playbackKey) { sample ->
                    range(sample.start, sample.end - 1).bytes
                }
            }
        } else {
            val first = chunkOrFetch(0L)
            val headerEnd = MediaCrypto.headerEnd(first, total)
            val header = if (headerEnd > first.size) first + range(first.size.toLong(), headerEnd - 1L).bytes
                else first.copyOf(headerEnd)
            prepared = MediaCrypto.prepare(header, info.key)
            if (prepared.samples.any { it.end > total }) throw IOException("视频样本超出资源大小")
        }
        return this
    }

    private data class TopLevelBox(
        val type: String,
        val start: Long,
        val payloadStart: Long,
        val end: Long
    )

    /** Scan top-level ISO-BMFF headers only; media payloads are skipped by declared size. */
    private fun scanTopLevelBoxes(): List<TopLevelBox> {
        val boxes = mutableListOf<TopLevelBox>()
        var offset = 0L
        while (offset + 8 <= total) {
            if (boxes.size >= 100_000) throw IOException("MP4 顶层 box 数量过多")
            val head = range(offset, offset + 7).bytes
            val size32 = ((head[0].toLong() and 255) shl 24) or
                ((head[1].toLong() and 255) shl 16) or
                ((head[2].toLong() and 255) shl 8) or
                (head[3].toLong() and 255)
            val type = String(head, 4, 4, Charsets.US_ASCII)
            if (type == "moof" || type == "mfra" || type == "sidx") throw IOException("不支持分片或索引式 MP4：$type")
            var headerSize = 8L
            val size = when (size32) {
                0L -> total - offset
                1L -> {
                    val extended = range(offset, offset + 15).bytes
                    headerSize = 16L
                    var value = 0L
                    for (i in 8..15) {
                        if (value > (Long.MAX_VALUE ushr 8)) throw IOException("MP4 扩展 box 大小溢出")
                        value = (value shl 8) or (extended[i].toLong() and 255)
                    }
                    value
                }
                else -> size32
            }
            if (size < headerSize || offset > Long.MAX_VALUE - size || offset + size > total) {
                throw IOException("MP4 顶层 box 范围异常")
            }
            boxes += TopLevelBox(type, offset, offset + headerSize, offset + size)
            offset += size
            if (size32 == 0L) break
        }
        if (offset != total || boxes.isEmpty()) throw IOException("MP4 顶层 box 链不完整")
        return boxes
    }

    /** Read a bounded metadata box in normal playback-sized HTTP ranges. */
    private fun readRange(start: Long, length: Long): ByteArray {
        if (length <= 0 || length > 16L * 1024 * 1024 || length > Int.MAX_VALUE) {
            throw IOException("MP4 moov 索引大小异常")
        }
        val result = ByteArray(length.toInt())
        var copied = 0
        while (copied < result.size) {
            val count = minOf(chunkBytes, result.size - copied)
            val bytes = range(start + copied, start + copied + count - 1L).bytes
            if (bytes.size != count) throw IOException("MP4 moov 分段读取不完整")
            bytes.copyInto(result, copied)
            copied += count
        }
        return result
    }

    /** Bounded warm-up: parses the header, keeps the first chunk resident, starts read-ahead. */
    @Synchronized fun warm(): RemoteVideo {
        prepare()
        synchronized(lock) { lastRead=0; ensureAheadLocked(); lock.notifyAll() }
        return this
    }

    /**
     * Warms the stream and, when given, widens the read-ahead window for a stream first parsed
     * with a smaller window (e.g. deep neighbour prefetch, later handed to a playback slot).
     */
    @Synchronized fun warm(aheadBytes: Long): RemoteVideo {
        if (aheadBytes > this.aheadBytes) this.aheadBytes = aheadBytes
        return warm()
    }

    /**
     * Widens the read-ahead window without rewinding the read cursor. Used when a
     * first-frame-only neighbour stream is promoted to the main playback slot.
     */
    @Synchronized fun widen(aheadBytes: Long): RemoteVideo {
        if (aheadBytes > this.aheadBytes) this.aheadBytes = aheadBytes
        synchronized(lock) { ensureAheadLocked(); lock.notifyAll() }
        return this
    }

    /**
     * 暂停后台预读：离开主路进入已播池/被新集顶替后，这条流不再需要继续往缓存里灌
     * 8~32MB，否则连续切集时新旧两路同时满速预读会把 512KB 的邻集首块挤到数秒。
     * 在途的预读块也立即取消，不等它白下完。
     */
    @Synchronized fun pauseAhead(): RemoteVideo {
        synchronized(lock) { aheadPaused = true; lock.notifyAll() }
        runCatching { aheadCall?.cancel() }
        return this
    }

    /** 恢复后台预读（重新回到主路且确认稳定播放后调用）。 */
    @Synchronized fun resumeAhead(): RemoteVideo {
        synchronized(lock) {
            aheadPaused = false
            ensureAheadLocked()
            lock.notifyAll()
        }
        return this
    }

    private fun ensureAheadLocked() {
        if(aheadBytes<=0 || aheadThread!=null || closed || total<=chunkBytes) return
        val thread=Thread({ aheadLoop() },"RemoteVideo-ahead")
        thread.isDaemon=true; aheadThread=thread; thread.start()
    }
    private fun nextMissingLocked(): Long {
        if(total<=0 || aheadPaused || aheadBytes<=0) return -1
        val aheadEnd=if(lastRead>Long.MAX_VALUE-aheadBytes) Long.MAX_VALUE else lastRead+aheadBytes
        val target=minOf(total,aheadEnd)
        var at=chunkStartAt(lastRead)
        while(at<target) { if(!cache.containsKey(at) && !inFlightLocked(at) && at !in aheadFailed) return at; at=nextChunkStart(at) }
        return -1
    }
    private fun evictLocked() {
        val floor=chunkStartAt(lastRead)
        cache.keys.filter { it!=0L && it<floor }.forEach { cache.remove(it) }

        // Failure bookkeeping is only useful while a failed chunk is inside the active
        // prefetch window. Drop stale offsets after forward playback or a seek.
        val aheadEnd=if(lastRead>Long.MAX_VALUE-aheadBytes) Long.MAX_VALUE else lastRead+aheadBytes
        val target=minOf(total,aheadEnd)
        val stale = { offset: Long -> offset < floor || offset >= target }
        aheadFailed.removeAll(stale)
        aheadAttempts.keys.removeAll(stale)
    }
    private fun aheadLoop() {
        while(true) {
            val next: Long
            try {
                next=synchronized(lock) {
                    var candidate=-1L
                    while(!closed && candidate<0L) {
                        candidate=if (aheadPaused) -1L else nextMissingLocked()
                        if(candidate<0L) lock.wait()
                    }
                    if(closed) -1L else { fetchingAhead=candidate; candidate }
                }
            } catch(e: InterruptedException) { return }
            if(next<0) return
            try {
                val chunk=fetchChunk(next,maxAttempts=1,trackAsAhead=true)
                synchronized(lock) { if(total==0L) total=chunk.total; if(!closed) { cache[next]=chunk.bytes; evictLocked() }; aheadFailed.remove(next); aheadAttempts.remove(next); fetchingAhead=-1L; aheadChunks++; fetchedBytes+=chunk.bytes.size; lock.notifyAll() }
            } catch(e: Exception) {
                // pauseAhead 取消在途请求 / 暂停后不再重试：不清失败计数，恢复后从同一块继续。
                if (aheadPaused) {
                    synchronized(lock) { fetchingAhead=-1L; lock.notifyAll() }
                    continue
                }
                // Runtime/parse errors from a malformed response must not escape this
                // daemon worker as an uncaught exception and crash the whole process.
                // They are marked permanent for this offset; foreground reads can retry.
                val stopRetry = synchronized(lock) {
                    fetchingAhead=-1L
                    val attempts = (aheadAttempts[next] ?: 0) + 1
                    aheadAttempts[next] = attempts
                    val permanent = e !is IOException || !NetworkRetry.isRetryable(e) || attempts >= 3
                    if (permanent) aheadFailed += next
                    lock.notifyAll()
                    permanent
                }
                if(closed || Thread.currentThread().isInterrupted) return
                if (stopRetry) continue
                try { Thread.sleep(1500) } catch(interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }
    fun read(start: Long,length: Int): ByteArray {
        val (size,end)=beginRead(start,length) ?: return byteArrayOf()
        val raw=ByteArray(size)
        copyInto(raw,0,start,end)
        // 明文流没有任何字节需要改写：decrypt 会把 raw 原样返回，不再复制一份。
        return MediaCrypto.decrypt(raw,start,info.key,prepared)
    }

    /**
     * 把 [start, start+length) 直接填进调用方缓冲（从 [targetOffset] 起），返回写入字节数；已到 EOF 返回 0。
     * 播放路径复用同一个缓冲，避免每次 512KB 都新分配一块再拷一遍（明文流全程只有「缓存块→目标缓冲」一次拷贝）。
     */
    fun readInto(target: ByteArray,targetOffset: Int,start: Long,length: Int): Int {
        require(targetOffset>=0 && length>=0 && targetOffset<=target.size-length) { "视频读取缓冲区范围无效" }
        val (size,end)=beginRead(start,length) ?: return 0
        copyInto(target,targetOffset,start,end)
        if(info.key==null && prepared.headerStart==0L && prepared.topLevelPsshOffsets.isEmpty()) return size
        // 密文流 / 需要改写 header 的流：解密要一份独立缓冲，与 read() 等价。
        val decrypted=MediaCrypto.decrypt(target.copyOfRange(targetOffset,targetOffset+size),start,info.key,prepared)
        decrypted.copyInto(target,targetOffset)
        return size
    }

    /**
     * 轻量带宽探测：从流尾部（避开播放已缓存的前段）发一次小的 Range 请求，
     * 实测吞吐写入 [lastDownloadBps]/[lastDownloadAtMs] 供弱网恢复判定消费。
     * 仅在「已降档且没有自然下载样本」时调用；离线本地文件或流未就绪直接返回 0。
     */
    fun probeBandwidth(bytes: Int = 256 * 1024): Long {
        if (closed || localFile != null) return 0L
        val size = total
        if (size <= 0L || bytes <= 0) return 0L
        val want = minOf(bytes.toLong(), size).toInt().coerceAtLeast(1)
        val start = (size - want).coerceAtLeast(0L)
        return try {
            val t0 = System.nanoTime()
            val res = range(start, size - 1, maxAttempts = 1, trackAsAhead = false)
            val elapsed = System.nanoTime() - t0
            if (res.bytes.size < 32 * 1024 || elapsed < MIN_SAMPLE_ELAPSED_NS) return 0L
            val bps = (res.bytes.size.toLong() * 8_000_000_000L) / elapsed
            if (bps <= 0L || bps > MAX_SAMPLE_BANDWIDTH_BPS) return 0L
            lastDownloadBps = bps
            lastDownloadBytes = res.bytes.size
            lastDownloadAtMs = System.currentTimeMillis()
            bps
        } catch (t: Throwable) {
            0L
        }
    }

    /** 校验读取范围、推进预读游标、把覆盖到的缓存块补齐。返回 (字节数, 结束偏移)；已到 EOF 返回 null。 */
    private fun beginRead(start: Long,length: Int): Pair<Int,Long>? {
        require(length in 1..chunkBytes && start>=0)
        if(closed) throw IOException("播放请求已取消")
        if(start>=total) return null
        val requestedEnd=if(start>Long.MAX_VALUE-length.toLong()) Long.MAX_VALUE else start+length.toLong()
        val end=minOf(total,requestedEnd)
        synchronized(lock) {
            if(closed) throw IOException("播放请求已取消")
            lastRead=start
            // Keep the current chunk and the first parsed header chunk; discard stale chunks after seeks.
            evictLocked()
            ensureAheadLocked()
            lock.notifyAll()
        }
        var at=start
        while(at<end) {
            val k=chunkStartAt(at)
            if(cached(k)) synchronized(lock) { hitChunks++ } else { synchronized(lock) { missChunks++ }; readChunk(k) }
            at=nextChunkStart(k)
        }
        return (end-start).toInt() to end
    }

    private fun copyInto(target: ByteArray,targetOffset: Int,start: Long,end: Long) {
        var pos=start; var written=0
        while(pos<end) {
            val k=chunkStartAt(pos)
            val chunk=chunkOrFetch(k)
            val from=(pos-k).toInt()
            val count=minOf(chunk.size-from,(end-pos).toInt())
            if(count<=0) throw IOException("视频分段数据不完整")
            System.arraycopy(chunk,from,target,targetOffset+written,count); written+=count; pos+=count
        }
    }
    override fun close() {
        // 多路径清理（主播放器/邻槽/已播池/取消协程）可能同时调用 close：
        // 只有第一条路径真正拆资源，后续调用直接返回，避免重复 cancel/close 干扰已移交的调用。
        if (!closeGuard.compareAndSet(false, true)) return
        synchronized(lock) { closed=true; lock.notifyAll() }
        aheadThread?.interrupt()
        synchronized(calls) {
            closed=true
            calls.toList().forEach { runCatching { it.cancel() } }
            calls.clear()
        }
        runCatching { localRaf?.close() }
        localRaf = null
    }
}

/** 低于 2ms 的样本视为计时精度异常（本地缓存/时钟抖动），不计入弱网带宽估计。 */
private const val MIN_SAMPLE_ELAPSED_NS = 2_000_000L
/** 10Gbps 以上的实测值明显异常（坏时钟/回环），丢弃避免弱网策略误判为带宽充足。 */
private const val MAX_SAMPLE_BANDWIDTH_BPS = 10_000_000_000L
