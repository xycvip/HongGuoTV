// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.IdentityHashMap

/**
 * 播放会话级资源账本：登记每个 ExoPlayer / RemoteVideo 的创建与释放，
 * 用于识别重复释放、未释放泄漏，并在会话退出时强制回收遗漏资源。
 *
 * 纯 JVM、线程安全；按引用身份而非 equals 跟踪（播放器/流没有值相等语义）。
 */
class PlaybackResourceLedger {
    enum class ReleaseOutcome { RELEASED, ALREADY_RELEASED, UNKNOWN }

    data class Snapshot(
        val livePlayers: Int,
        val liveRemotes: Int,
        val createdPlayers: Long,
        val releasedPlayers: Long,
        val createdRemotes: Long,
        val releasedRemotes: Long,
        val duplicateReleases: Long,
        val unknownReleases: Long,
        val peakLivePlayers: Int,
        val peakLiveRemotes: Int,
    ) {
        val liveTotal: Int get() = livePlayers + liveRemotes
    }

    data class Leaks(val players: List<Any>, val remotes: List<Any>) {
        val isEmpty: Boolean get() = players.isEmpty() && remotes.isEmpty()
    }

    private class Entry(var released: Boolean)

    private val lock = Any()
    private val players = IdentityHashMap<Any, Entry>()
    private val remotes = IdentityHashMap<Any, Entry>()
    private var createdPlayers = 0L
    private var releasedPlayers = 0L
    private var createdRemotes = 0L
    private var releasedRemotes = 0L
    private var duplicateReleases = 0L
    private var unknownReleases = 0L
    private var peakLivePlayers = 0
    private var peakLiveRemotes = 0

    fun trackPlayer(resource: Any) {
        synchronized(lock) {
            if (players.containsKey(resource)) return
            players[resource] = Entry(false)
            createdPlayers++
            val live = liveCount(players)
            if (live > peakLivePlayers) peakLivePlayers = live
        }
    }

    fun releasePlayer(resource: Any): ReleaseOutcome = release(players, resource, isPlayer = true)

    fun trackRemote(resource: Any) {
        synchronized(lock) {
            if (remotes.containsKey(resource)) return
            remotes[resource] = Entry(false)
            createdRemotes++
            val live = liveCount(remotes)
            if (live > peakLiveRemotes) peakLiveRemotes = live
        }
    }

    fun releaseRemote(resource: Any): ReleaseOutcome = release(remotes, resource, isPlayer = false)

    private fun release(
        table: IdentityHashMap<Any, Entry>,
        resource: Any,
        isPlayer: Boolean,
    ): ReleaseOutcome = synchronized(lock) {
        val entry = table[resource]
        when {
            entry == null -> {
                unknownReleases++
                ReleaseOutcome.UNKNOWN
            }
            entry.released -> {
                duplicateReleases++
                ReleaseOutcome.ALREADY_RELEASED
            }
            else -> {
                entry.released = true
                if (isPlayer) releasedPlayers++ else releasedRemotes++
                ReleaseOutcome.RELEASED
            }
        }
    }

    private fun liveCount(table: IdentityHashMap<Any, Entry>): Int {
        var count = 0
        table.values.forEach { if (!it.released) count++ }
        return count
    }

    fun openPlayers(): List<Any> = synchronized(lock) {
        players.entries.filter { !it.value.released }.map { it.key }
    }

    fun openRemotes(): List<Any> = synchronized(lock) {
        remotes.entries.filter { !it.value.released }.map { it.key }
    }

    /** 取出仍存活资源并标记为已释放：会话退出时用来检测/回收泄漏。 */
    fun forceReleaseOpen(): Leaks = synchronized(lock) {
        val openPlayers = players.entries.filter { !it.value.released }
        val openRemotes = remotes.entries.filter { !it.value.released }
        openPlayers.forEach { it.value.released = true; releasedPlayers++ }
        openRemotes.forEach { it.value.released = true; releasedRemotes++ }
        Leaks(openPlayers.map { it.key }, openRemotes.map { it.key })
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            livePlayers = liveCount(players),
            liveRemotes = liveCount(remotes),
            createdPlayers = createdPlayers,
            releasedPlayers = releasedPlayers,
            createdRemotes = createdRemotes,
            releasedRemotes = releasedRemotes,
            duplicateReleases = duplicateReleases,
            unknownReleases = unknownReleases,
            peakLivePlayers = peakLivePlayers,
            peakLiveRemotes = peakLiveRemotes,
        )
    }
}
