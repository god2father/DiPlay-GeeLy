package com.shilapi.xcertplay

import android.content.Context
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class MediaBufferPersistenceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)

    @Before fun clearPreferences() {
        prefs.edit().clear().apply()
    }

    @Test fun freshInstallUsesTheDefaultForBothTransports() {
        assertEquals(300, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
        assertEquals(300, AirPlayPersistence.loadMediaBufferMillis(context, wireless = false))
    }

    @Test fun kx11UsesTheLongerWirelessDefaultUntilTheUserSavesAValue() {
        val originalModel = Build.MODEL
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", "KX11_A2")
            assertEquals(1000, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
            assertEquals(300, AirPlayPersistence.loadMediaBufferMillis(context, wireless = false))

            for (saved in listOf(300, 500, 1000)) {
                AirPlayPersistence.saveMediaBufferMillis(context, wireless = true, millis = saved)
                assertEquals(saved, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
                assertEquals(300, AirPlayPersistence.loadMediaBufferMillis(context, wireless = false))
            }
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", originalModel)
        }
    }

    @Test fun wiredAndWirelessAreSavedSeparately() {
        AirPlayPersistence.saveMediaBufferMillis(context, wireless = false, millis = 50)
        AirPlayPersistence.saveMediaBufferMillis(context, wireless = true, millis = 1000)
        assertEquals(50, AirPlayPersistence.loadMediaBufferMillis(context, wireless = false))
        assertEquals(1000, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
    }

    @Test fun sharedDelayFromEarlierVersionsCarriesOverToWired() {
        prefs.edit().putInt("media_buffer_ms", 50).apply()
        assertEquals(50, AirPlayPersistence.loadMediaBufferMillis(context, wireless = false))
        // 50 ms is not a wireless preset, so wireless falls back to the default.
        assertEquals(300, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
    }

    @Test fun changingWirelessDoesNotMoveAnInheritedWiredDelay() {
        prefs.edit().putInt("media_buffer_ms", 500).apply()
        AirPlayPersistence.saveMediaBufferMillis(context, wireless = true, millis = 1000)
        assertEquals(500, AirPlayPersistence.loadMediaBufferMillis(context, wireless = false))
        assertEquals(1000, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
    }

    @Test fun wirelessRejectsWiredOnlyPresets() {
        AirPlayPersistence.saveMediaBufferMillis(context, wireless = true, millis = 100)
        assertEquals(300, AirPlayPersistence.loadMediaBufferMillis(context, wireless = true))
    }
}
