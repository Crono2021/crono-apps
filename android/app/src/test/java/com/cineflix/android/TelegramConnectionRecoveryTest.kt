package com.cineflix.android

import com.cineflix.android.TelegramEngine.Companion.ConnectionHealth
import com.cineflix.android.TelegramEngine.Companion.ForegroundReconnectAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramConnectionRecoveryTest {

    @Test
    fun longBackgroundStayForcesSocketResetEvenIfCachedHealthLookedReady() {
        // Classic Samsung/Android scenario: minimized for 10 minutes while TCP socket was frozen/killed
        val action = TelegramEngine.classifyForegroundReconnectAction(
            awayMs = 10 * 60_000L,
            health = ConnectionHealth.READY,
            sinceLastActivityMs = 10 * 60_000L
        )
        assertEquals(ForegroundReconnectAction.FORCE_SOCKET_RESET, action)
    }

    @Test
    fun briefSwitchWithFreshHealthyConnectionSkipsReconnect() {
        val action = TelegramEngine.classifyForegroundReconnectAction(
            awayMs = 4_000L,
            health = ConnectionHealth.READY,
            sinceLastActivityMs = 5_000L
        )
        assertEquals(ForegroundReconnectAction.NONE, action)
    }

    @Test
    fun mediumBackgroundStayOrStaleIdleProbesConnection() {
        assertEquals(
            ForegroundReconnectAction.PROBE,
            TelegramEngine.classifyForegroundReconnectAction(
                awayMs = 30_000L,
                health = ConnectionHealth.READY,
                sinceLastActivityMs = 30_000L
            )
        )
        assertEquals(
            ForegroundReconnectAction.PROBE,
            TelegramEngine.classifyForegroundReconnectAction(
                awayMs = 2_000L,
                health = ConnectionHealth.READY,
                sinceLastActivityMs = 60_000L
            )
        )
    }

    @Test
    fun unhealthyConnectionEscalatesToForceResetAfterShortBackground() {
        assertEquals(
            ForegroundReconnectAction.PROBE,
            TelegramEngine.classifyForegroundReconnectAction(
                awayMs = 3_000L,
                health = ConnectionHealth.CONNECTING,
                sinceLastActivityMs = 3_000L
            )
        )
        assertEquals(
            ForegroundReconnectAction.FORCE_SOCKET_RESET,
            TelegramEngine.classifyForegroundReconnectAction(
                awayMs = 20_000L,
                health = ConnectionHealth.WAITING_FOR_NETWORK,
                sinceLastActivityMs = 20_000L
            )
        )
    }

    @Test
    fun botCompletionAndNotFoundRepliesAreDetectedAccurately() {
        assertTrue(TelegramEngine.isBotCompletionReply("✅ Envío completado: 12 mensajes reenviados."))
        assertTrue(TelegramEngine.isBotCompletionReply("El contenido está listo"))
        assertFalse(TelegramEngine.isBotCompletionReply("Buscando temporada 1..."))

        assertTrue(TelegramEngine.isBotEmptyOrNotFoundReply("No se encontraron resultados para esa película"))
        assertTrue(TelegramEngine.isBotEmptyOrNotFoundReply("No hay episodios en esta temporada"))
        assertTrue(TelegramEngine.isBotEmptyOrNotFoundReply("Película no encontrada"))
        assertFalse(TelegramEngine.isBotEmptyOrNotFoundReply("Enviando episodios..."))
    }
}
