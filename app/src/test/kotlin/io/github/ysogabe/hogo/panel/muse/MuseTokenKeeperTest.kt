package io.github.ysogabe.hogo.panel.muse

import io.github.ysogabe.hogo.panel.MusePartnerState
import io.github.ysogabe.hogo.panel.VoiceRoute
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MuseTokenKeeperTest {
    @get:Rule val temp = TemporaryFolder()

    private inner class Fixture {
        var now = 100L
        var route = VoiceRoute.MUSE
        var online = true
        var changes = 0
        val dir = temp.newFolder()
        val store = MuseStore(dir, FakeMuseCipher()) { now }
        val api = FakeMuseRefreshApi()
        val keeper = MuseTokenKeeper(store, api, { route }, { now }, { online }) { changes++ }

        init {
            dir.resolve("sdk_token.in").writeText(stage3SdkToken)
            assertTrue(store.importPendingSdkToken {})
            store.saveNewPairing(stage3Pairing())
            store.confirmPartner()
        }
    }

    private class FakeMuseRefreshApi : MuseRefreshApi {
        var calls = 0
        var answer = { TokenRefreshAnswer("next-access", "next-refresh", 200) }

        override fun refresh(accessToken: String, refreshToken: String, sdkToken: String, apiRoot: String): TokenRefreshAnswer {
            calls++
            return answer()
        }
    }

    @Test fun refreshAtThreeHoursAndAfterClockReversal() = with(Fixture()) {
        try {
            now += MuseTokenKeeper.THREE_HOURS_MS - 1
            assertEquals(RefreshResult.SKIPPED_FRESH, keeper.refreshNow())
            now++
            assertEquals(RefreshResult.UPDATED, keeper.refreshNow())
            assertEquals(RefreshResult.SKIPPED_FRESH, keeper.refreshNow())
            assertEquals(1, api.calls)
            now--
            assertEquals(RefreshResult.UPDATED, keeper.refreshNow())
            assertEquals(2, api.calls)
            assertEquals(2, changes)
        } finally {
            keeper.shutdown()
        }
    }

    @Test fun offAndOfflineSkipThenUnauthorizedInvalidates() = with(Fixture()) {
        try {
            route = VoiceRoute.OFF
            assertEquals(RefreshResult.SKIPPED_OFF, keeper.refreshNow(force = true))
            route = VoiceRoute.MUSE
            online = false
            assertEquals(RefreshResult.SKIPPED_OFFLINE, keeper.refreshNow(force = true))
            assertEquals(0, api.calls)
            online = true
            api.answer = { TokenRefreshAnswer(null, null, 401) }
            assertEquals(RefreshResult.UNAUTHORIZED, keeper.refreshNow(force = true))
            assertEquals(MusePartnerState.INVALIDATED, store.partnerState())
            assertTrue(store.invalidatedWithin24h())
            now += 86_400_001L
            assertFalse(store.invalidatedWithin24h())
            assertEquals(RefreshResult.SKIPPED_STATE, keeper.refreshNow(force = true))
        } finally {
            keeper.shutdown()
        }
    }

    @Test fun delayedResponseAfterUnpairIsDiscarded() = with(Fixture()) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        api.answer = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            TokenRefreshAnswer("next-access", "next-refresh", 200)
        }
        val refresh = FutureTask { keeper.refreshNow(force = true) }
        Thread(refresh).apply { isDaemon = true }.start()
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(dir.resolve("rotation.json").exists())
            store.unpair()
            release.countDown()
            assertEquals(RefreshResult.SKIPPED_STATE, refresh.get(5, TimeUnit.SECONDS))
            assertTrue(dir.listFiles()!!.isEmpty())
            assertEquals(0, changes)
        } finally {
            release.countDown()
            keeper.shutdown()
        }
    }
}
