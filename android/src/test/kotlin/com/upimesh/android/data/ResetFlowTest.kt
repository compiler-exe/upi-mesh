package com.upimesh.android.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ResetFlowTest {
    private val calls = mutableListOf<String>()

    private fun reset(
        freeAfterSync: Long = 0,
        syncFails: Boolean = false,
        unloadFails: Boolean = false,
        pendingPaise: Long = 0,
    ) = runBlocking {
        var free = 999L // stale figure from before the sync; must never be unloaded
        runReset(
            onStep = { calls += it.name },
            sync = { if (syncFails) throw IOException("offline"); free = freeAfterSync; calls += "sync" },
            freePaise = { free },
            unload = { if (unloadFails) throw IOException("lost"); free -= it; calls += "unload $it" },
            eraseIfSafe = { resetBlocker(0, free, pendingPaise)?.let { throw ResetBlockedException(it) }; calls += "erase" },
        )
    }

    @Test
    fun `uploads, returns the money, then erases`() {
        reset(freeAfterSync = 500)
        assertEquals(listOf("UPLOADING", "sync", "RETURNING", "unload 500", "ERASING", "erase"), calls)
    }

    @Test
    fun `empty wallet skips the unload`() {
        reset(freeAfterSync = 0)
        assertEquals(listOf("UPLOADING", "sync", "ERASING", "erase"), calls)
    }

    @Test
    fun `failed sync neither unloads nor erases`() {
        assertThrows(IOException::class.java) { reset(syncFails = true) }
        assertEquals(listOf("UPLOADING"), calls)
    }

    @Test
    fun `failed unload does not erase`() {
        assertThrows(IOException::class.java) { reset(freeAfterSync = 500, unloadFails = true) }
        assertEquals(listOf("UPLOADING", "sync", "RETURNING"), calls)
    }

    @Test
    fun `pending sent payment stops the erase after sync and unload succeed`() {
        val e = assertThrows(ResetBlockedException::class.java) { reset(freeAfterSync = 500, pendingPaise = 12_300) }
        assertEquals(listOf("UPLOADING", "sync", "RETURNING", "unload 500", "ERASING"), calls)
        assertTrue(e.message!!, e.message!!.contains("123") && e.message!!.contains("old device"))
    }

    @Test
    fun `erasing is safe only when nothing is left`() {
        assertNull(resetBlocker(packets = 0, freePaise = 0, pendingPaise = 0))
        assertNotNull(resetBlocker(packets = 1, freePaise = 0, pendingPaise = 0))
        assertNotNull(resetBlocker(packets = 0, freePaise = 1, pendingPaise = 0))
        assertNotNull(resetBlocker(packets = 0, freePaise = 0, pendingPaise = 1))
    }
}
