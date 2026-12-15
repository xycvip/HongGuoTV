package com.hongguotv.core

import org.junit.Assert.assertSame
import org.junit.Test

class NetworkTuningTest {
    @Test
    fun `clients share the process connection pool`() {
        val first = NetworkTuning.client()
        val second = NetworkTuning.client()

        assertSame(first.connectionPool, second.connectionPool)
    }
}
