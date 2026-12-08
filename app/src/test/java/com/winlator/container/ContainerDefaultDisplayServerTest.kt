package com.winlator.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * VoxDeck fork policy: new containers always default to Winlator's built-in
 * X11 server, on every GPU and API level. Upstream Winlator/GameNative
 * defaults Adreno devices on API 29+ to gamescope; this fork deliberately
 * does not (see Container.defaultDisplayServer: the gamescope/Xwayland path
 * SIGABRTs on Android 16/17 devices, and the X11 server keeps keyboard and
 * Direct Touch injection wired directly to Wine). Gamescope remains a
 * user-selectable display server in the container graphics settings, gated
 * by [Container.isGamescopeSupported] — only the default differs.
 */
@RunWith(RobolectricTestRunner::class)
class ContainerDefaultDisplayServerTest {

    @Test
    fun `adreno on API 29 or newer still defaults to x11 by fork policy`() {
        assertEquals(Container.DISPLAY_SERVER_X11, Container.defaultDisplayServer(true, 29))
        assertEquals(Container.DISPLAY_SERVER_X11, Container.defaultDisplayServer(true, 36))
    }

    @Test
    fun `adreno below API 29 defaults to x11`() {
        assertEquals(Container.DISPLAY_SERVER_X11, Container.defaultDisplayServer(true, 28))
        assertEquals(Container.DISPLAY_SERVER_X11, Container.defaultDisplayServer(true, 26))
    }

    @Test
    fun `non-adreno defaults to x11 at every API level`() {
        assertEquals(Container.DISPLAY_SERVER_X11, Container.defaultDisplayServer(false, 28))
        assertEquals(Container.DISPLAY_SERVER_X11, Container.defaultDisplayServer(false, 36))
    }

    @Test
    fun `gamescope support follows the ASurfaceControl API floor`() {
        assertFalse(Container.isGamescopeSupported(28))
        assertTrue(Container.isGamescopeSupported(29))
    }
}
