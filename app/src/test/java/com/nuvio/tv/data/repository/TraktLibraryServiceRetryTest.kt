package com.nuvio.tv.data.repository

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.TraktAuthState
import com.nuvio.tv.data.remote.api.TraktApi
import com.nuvio.tv.data.remote.dto.trakt.TraktIdsDto
import com.nuvio.tv.data.remote.dto.trakt.TraktListItemDto
import com.nuvio.tv.data.remote.dto.trakt.TraktShowDto
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TraktLibraryServiceRetryTest {

    @Test
    fun `a failed first download is tried again while the library page stays open`() = runBlocking {
        val offline = AtomicBoolean(true)
        val delaysSet = CompletableDeferred<Unit>()
        val fetches = AtomicInteger(0)
        val show = TraktListItemDto(
            rank = 1,
            type = "show",
            show = TraktShowDto(title = "Show", year = 2026, ids = TraktIdsDto(trakt = 10, imdb = "tt0000001"))
        )
        val api = mockk<TraktApi>(relaxed = true)
        coEvery { api.getUserWatchlist(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            delaysSet.await()
            fetches.incrementAndGet()
            if (offline.get()) throw IOException("offline")
            Response.success(if (thirdArg<String>() == "shows") listOf(show) else emptyList())
        }
        coEvery { api.getUserLists(any(), any()) } returns Response.success(emptyList())
        val auth = mockk<TraktAuthService>()
        coEvery { auth.executeAuthorizedRequest<Any>(any()) } coAnswers {
            firstArg<suspend (String) -> Response<Any>>()("Bearer test-token")
        }
        coEvery { auth.getCurrentAuthState() } returns TraktAuthState(accessToken = "access", refreshToken = "refresh")
        val profiles = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) }
        val service = TraktLibraryService(mockk(relaxed = true), api, auth, profiles)
        service.emptyRetryDelaysMs = List(20) { 200L }
        delaysSet.complete(Unit)

        val items = MutableStateFlow(emptyList<String>())
        val page = launch(Dispatchers.Default) {
            service.observeAllItems().collect { entries -> items.value = entries.map { it.id } }
        }
        withTimeout(2_000) { while (fetches.get() < 2) delay(10) }
        assertTrue(items.value.isEmpty())

        offline.set(false)

        withTimeout(3_000) { items.first { it == listOf("tt0000001") } }
        page.cancel()
    }
}
