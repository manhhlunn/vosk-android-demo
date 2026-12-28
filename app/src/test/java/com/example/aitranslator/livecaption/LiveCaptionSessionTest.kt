package com.example.aitranslator.livecaption

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCaptionSessionTest {
    private val captions = LiveCaptionSystemController.SETTING_ODI_CAPTIONS_ENABLED
    private val services = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    private val accessibility = Settings.Secure.ACCESSIBILITY_ENABLED
    private val component = "example/example.CaptionService"
    private val other = "other/other.Service"
    private val values = mutableMapOf(captions to "0", services to "", accessibility to "0")
    private val writes = mutableListOf<String>()

    private fun session(rejected: Set<String> = emptySet()) = LiveCaptionSystemController.Session(
        packageName = "example",
        className = "example.CaptionService",
        read = values::get,
        write = { key, value ->
            writes.add(key)
            if (key !in rejected) values[key] = value
            key !in rejected
        }
    )

    @Test
    fun `preexisting captions and service in short form receive no writes`() {
        values[captions] = "1"
        values[accessibility] = "1"
        values[services] = "$other:example/.CaptionService"
        val session = session()
        session.start()
        session.stop()
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `session restores all three switches when initially off`() {
        val before = values.toMap()
        val session = session()
        session.start()
        assertEquals("1", values[captions])
        assertEquals(component, values[services])
        assertEquals("1", values[accessibility])
        session.stop()
        assertEquals(before, values)
    }

    @Test
    fun `preserves device captions while removing only the temporarily added service`() {
        values[captions] = "1"
        values[services] = other
        values[accessibility] = "1"
        val before = values.toMap()
        val session = session()
        session.start()
        assertEquals("$other:$component", values[services])
        session.stop()
        assertEquals(before, values)
        assertEquals(listOf(services, services), writes)
    }

    @Test
    fun `global switch returns to off if the service was listed but inactive`() {
        values[services] = component
        val before = values.toMap()
        val session = session()
        session.start()
        assertEquals("1", values[accessibility])
        session.stop()
        assertEquals(before, values)
    }

    @Test
    fun `preserves an unrelated accessibility service enabled during translation`() {
        val session = session()
        session.start()
        values[services] = "$component:$other"
        session.stop()
        assertEquals(other, values[services])
        assertEquals("1", values[accessibility])
        assertEquals("0", values[captions])
    }

    @Test
    fun `failed writes do not grant ownership of user settings`() {
        val session = session(rejected = setOf(services, captions))
        session.start()
        values[captions] = "1"
        values[services] = component
        values[accessibility] = "1"
        writes.clear()
        session.stop()
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `partial setup still removes the service when global setting write fails`() {
        val before = values.toMap()
        val session = session(rejected = setOf(accessibility))
        session.start()
        assertEquals(component, values[services])
        session.stop()
        assertEquals(before, values)
    }

    @Test
    fun `persisted ownership survives process restart and still restores all switches on stop`() {
        val before = values.toMap()
        var saved: LiveCaptionSystemController.PersistedSessionState? = null
        val store = object : LiveCaptionSystemController.SessionStore {
            override fun load() = saved
            override fun save(state: LiveCaptionSystemController.PersistedSessionState) {
                saved = state
            }
            override fun clear() {
                saved = null
            }
        }
        val firstSession = LiveCaptionSystemController.Session(
            packageName = "example",
            className = "example.CaptionService",
            read = values::get,
            write = { key, value ->
                writes.add(key)
                values[key] = value
                true
            },
            store = store
        )
        firstSession.start()
        assertEquals("1", values[captions])
        assertEquals(component, values[services])
        assertEquals("1", values[accessibility])

        // Giả lập tiến trình bị Android kill rồi START_STICKY tạo Session mới mà chưa gọi stop()
        writes.clear()
        val restartedSession = LiveCaptionSystemController.Session(
            packageName = "example",
            className = "example.CaptionService",
            read = values::get,
            write = { key, value ->
                writes.add(key)
                values[key] = value
                true
            },
            store = store
        )
        restartedSession.start()
        assertTrue(writes.isEmpty())

        restartedSession.stop()
        assertEquals(before, values)
        assertEquals(null, saved)
    }

    @Test
    fun `restorePersistedIfAny cleans up an orphaned session and returns false once cleared`() {
        val before = values.toMap()
        var saved: LiveCaptionSystemController.PersistedSessionState? = null
        val store = object : LiveCaptionSystemController.SessionStore {
            override fun load() = saved
            override fun save(state: LiveCaptionSystemController.PersistedSessionState) {
                saved = state
            }
            override fun clear() {
                saved = null
            }
        }
        val crashedSession = LiveCaptionSystemController.Session(
            packageName = "example",
            className = "example.CaptionService",
            read = values::get,
            write = { key, value ->
                writes.add(key)
                values[key] = value
                true
            },
            store = store
        )
        crashedSession.start()
        assertEquals("1", values[captions])
        assertEquals(component, values[services])
        assertEquals("1", values[accessibility])

        // App restarts without entering Live Caption mode (e.g. opens app or switches to Audio/OCR)
        writes.clear()
        val recoverySession = LiveCaptionSystemController.Session(
            packageName = "example",
            className = "example.CaptionService",
            read = values::get,
            write = { key, value ->
                writes.add(key)
                values[key] = value
                true
            },
            store = store
        )
        assertTrue(recoverySession.restorePersistedIfAny())
        assertEquals(before, values)
        assertEquals(null, saved)
        assertEquals(false, recoverySession.restorePersistedIfAny())
    }

    @Test
    fun `calling stop twice does not overwrite user settings enabled after first stop`() {
        val session = session()
        session.start()
        session.stop()

        // Người dùng tự bật lại Live Caption và Accessibility sau khi dừng phiên
        values[captions] = "1"
        values[services] = "$other:$component"
        values[accessibility] = "1"
        writes.clear()

        session.stop()
        assertTrue(writes.isEmpty())
        assertEquals("1", values[captions])
        assertEquals("$other:$component", values[services])
        assertEquals("1", values[accessibility])
    }

    @Test
    fun `partial restore failure retains un-restored flags in store for subsequent retry`() {
        val before = values.toMap()
        var saved: LiveCaptionSystemController.PersistedSessionState? = null
        val store = object : LiveCaptionSystemController.SessionStore {
            override fun load() = saved
            override fun save(state: LiveCaptionSystemController.PersistedSessionState) {
                saved = state
            }
            override fun clear() {
                saved = null
            }
        }
        val rejected = mutableSetOf<String>()
        val session = LiveCaptionSystemController.Session(
            packageName = "example",
            className = "example.CaptionService",
            read = values::get,
            write = { key, value ->
                writes.add(key)
                if (key !in rejected) {
                    values[key] = value
                    true
                } else {
                    false
                }
            },
            store = store
        )

        session.start()
        assertEquals("1", values[captions])
        assertEquals(component, values[services])
        assertEquals("1", values[accessibility])

        // Giả lập lỗi tạm thời khi tắt Live Caption, còn Accessibility vẫn tắt thành công
        writes.clear()
        rejected.add(captions)
        session.stop()
        assertEquals("1", values[captions])
        assertEquals("", values[services])
        assertEquals("0", values[accessibility])
        assertEquals(
            LiveCaptionSystemController.PersistedSessionState(
                addedService = false,
                enabledAccessibility = false,
                enabledCaptions = true,
                initialServices = emptySet()
            ),
            saved
        )

        // Lần retry sau đó chỉ thử khôi phục đúng switch còn dang dở rồi xóa store
        writes.clear()
        rejected.clear()
        val recoverySession = LiveCaptionSystemController.Session(
            packageName = "example",
            className = "example.CaptionService",
            read = values::get,
            write = { key, value ->
                writes.add(key)
                values[key] = value
                true
            },
            store = store
        )
        assertTrue(recoverySession.restorePersistedIfAny())
        assertEquals(listOf(captions), writes)
        assertEquals(before, values)
        assertEquals(null, saved)
    }
}
