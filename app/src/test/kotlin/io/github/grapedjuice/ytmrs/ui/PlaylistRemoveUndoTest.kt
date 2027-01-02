package io.github.grapedjuice.ytmrs.ui

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.grapedjuice.ytmrs.innertube.InnerTube
import io.github.grapedjuice.ytmrs.innertube.Session
import io.github.grapedjuice.ytmrs.innertube.Track
import io.github.grapedjuice.ytmrs.player.YtmServices
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class PlaylistRemoveUndoTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val trackA = Track("a", "A", setVideoId = "S1")
    private val trackB = Track("b", "B", setVideoId = "S2")
    private val trackC = Track("c", "C", setVideoId = "S3")

    private lateinit var scope: CoroutineScope
    private lateinit var server: FakeServer
    private lateinit var api: InnerTube
    private lateinit var pages: PageData
    private lateinit var editor: PlaylistEditor
    private lateinit var library: LibraryModel

    private class FakeServer : Interceptor {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile var failRemove = false
        @Volatile var failDelete = false
        @Volatile var serverTracks: List<Track> = listOf(
            Track("a", "A", setVideoId = "S1"),
            Track("b", "B", setVideoId = "S2"),
            Track("c", "C", setVideoId = "S3"),
        )

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            val body = request.body?.let { b -> Buffer().also(b::writeTo).readUtf8() }.orEmpty()
            val answer = when {
                path.endsWith("/browse") -> {
                    requests += "browse" to body
                    playlistJson(serverTracks)
                }
                path.endsWith("/edit_playlist") -> {
                    requests += "edit" to body
                    if ("ACTION_REMOVE_VIDEO" in body && failRemove) throw IOException("refused")
                    """{"status":"STATUS_SUCCEEDED"}"""
                }
                path.endsWith("/playlist/delete") -> {
                    requests += "delete" to body
                    if (failDelete) throw IOException("refused")
                    """{"status":"STATUS_SUCCEEDED"}"""
                }
                else -> {
                    """{"INNERTUBE_CONTEXT_GL":"US","VISITOR_DATA":"made-up","INNERTUBE_CLIENT_VERSION":"1.0"}"""
                }
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("")
                .body(answer.toResponseBody("application/json".toMediaType()))
                .build()
        }

        private fun playlistJson(tracks: List<Track>): String {
            val items = tracks.joinToString(",") { t ->
                """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"${t.id}","playlistSetVideoId":"${t.setVideoId}"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"${t.title}"}]}}}]}}"""
            }
            return """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Test"}]},"secondSubtitle":{"runs":[{"text":"${tracks.size} songs"}]}}}]}}}}],"secondaryContents":{"sectionListRenderer":{"contents":[{"musicPlaylistShelfRenderer":{"contents":[$items]}}]}}}}}"""
        }
    }

    private fun forgetSingletons() {
        for (c in listOf(AppModel::class.java, Likes::class.java, YtmServices::class.java)) {
            c.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }

    private fun awaitUntil(message: String, timeoutMs: Long = 5_000L, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) throw AssertionError(message)
            Thread.sleep(10)
        }
    }

    private fun shownItems(pid: String = "PL1"): List<Track> =
        (pages.playlist(pid).state.value as Load.Ready).value.items

    private fun shownCount(pid: String = "PL1"): Long? =
        (pages.playlist(pid).state.value as Load.Ready).value.head.count

    private fun removeRequests() = server.requests.filter { it.first == "edit" && "ACTION_REMOVE_VIDEO" in it.second }

    @Before
    fun setUp() {
        forgetSingletons()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        server = FakeServer()
        api = InnerTube(OkHttpClient.Builder().addInterceptor(server).build()).apply {
            account = Session(cookie = "SAPISID=made-up")
        }
        pages = PageData(api, scope) { "US" }
        library = AppModel.get(context).library
        editor = PlaylistEditor(api, scope, pages, library)
        pages.playlist("PL1")
        awaitUntil("Playlist did not load") { pages.playlist("PL1").state.value is Load.Ready }
        // Give the page a known song count for count assertions.
        pages.playlist("PL1").update { it.copy(head = it.head.copy(count = 3L)) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        forgetSingletons()
    }

    @Test
    fun removeUndoableHidesImmediatelyWithoutNetworkAndRestoresExactPosition() {
        val pending = editor.removeUndoable("PL1", trackB) { error("No error expected") }!!
        assertEquals(1, pending.count)
        assertEquals(listOf("a", "c"), shownItems().map { it.id })
        assertEquals(2L, shownCount())
        assertTrue(removeRequests().isEmpty())

        pending.undo()
        assertEquals(listOf("a", "b", "c"), shownItems().map { it.id })
        assertEquals(3L, shownCount())

        // A later commit after undo is a no-op with zero requests.
        pending.commit()
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(50)
        assertTrue(removeRequests().isEmpty())
    }

    @Test
    fun commitSendsRemoveOnceWithExactVideoAndSetVideoId() {
        val pending = editor.removeUndoable("PL1", trackB) { error("No error expected") }!!
        assertTrue(removeRequests().isEmpty())

        pending.commit()
        awaitUntil("Remove request was not sent") { removeRequests().size == 1 }
        val body = removeRequests().single().second
        assertTrue(body.contains("\"removedVideoId\":\"b\""))
        assertTrue(body.contains("\"setVideoId\":\"S2\""))

        // Calling commit again is a no-op.
        pending.commit()
        Thread.sleep(50)
        assertEquals(1, removeRequests().size)
    }

    @Test
    fun removeAllUndoableRemovesAndRestoresAllTracksAtOriginalIndexes() {
        val pending = editor.removeAllUndoable("PL1", listOf(trackA, trackC, trackC)) { error("No error expected") }!!
        assertEquals(2, pending.count)
        assertEquals(listOf("b"), shownItems().map { it.id })
        assertEquals(1L, shownCount())
        assertTrue(removeRequests().isEmpty())

        pending.undo()
        assertEquals(listOf("a", "b", "c"), shownItems().map { it.id })
        assertEquals(3L, shownCount())

        pending.commit()
        Thread.sleep(50)
        assertTrue(removeRequests().isEmpty())
    }

    @Test
    fun refusedCommitRollsBackTrackAndCountAndReportsError() {
        server.failRemove = true
        val errors = CopyOnWriteArrayList<Int>()
        val pending = editor.removeUndoable("PL1", trackB) { errors += it }!!
        assertEquals(listOf("a", "c"), shownItems().map { it.id })
        assertEquals(2L, shownCount())

        pending.commit()
        awaitUntil("Error was not reported") { errors.size == 1 }
        awaitUntil("Track was not restored") { shownItems().map { it.id } == listOf("a", "b", "c") }
        assertEquals(3L, shownCount())
    }

    @Test
    fun replacingToastCommitsFirstAndKeepsSecondUndoable() {
        val toasts = Toasts()
        val first = editor.removeUndoable("PL1", trackA) { error("No error expected") }!!
        toasts.toast("Removed 1", undo = first.undo, onGone = first.commit)
        assertEquals(listOf("b", "c"), shownItems().map { it.id })
        assertTrue(removeRequests().isEmpty())

        val second = editor.removeUndoable("PL1", trackB) { error("No error expected") }!!
        toasts.toast("Removed 2", undo = second.undo, onGone = second.commit)
        assertEquals(listOf("c"), shownItems().map { it.id })
        assertEquals(1L, shownCount())

        awaitUntil("First removal was not committed") { removeRequests().size == 1 }
        assertTrue(removeRequests().single().second.contains("\"removedVideoId\":\"a\""))

        // Second removal is still undoable and restores trackB before trackC.
        second.undo()
        assertEquals(listOf("b", "c"), shownItems().map { it.id })
        assertEquals(2L, shownCount())
        Thread.sleep(50)
        assertEquals(1, removeRequests().size)
    }

    @Test
    fun moveFlushesPendingRemovalFirst() {
        editor.removeUndoable("PL1", trackB) { error("No error expected") }!!
        assertTrue(removeRequests().isEmpty())

        editor.move("PL1", 0, 1) { error("No error expected") }
        awaitUntil("Move and removal were not both sent") {
            server.requests.count { it.first == "edit" } == 2
        }
        val edits = server.requests.filter { it.first == "edit" }.map { it.second }
        assertTrue(edits[0].contains("ACTION_REMOVE_VIDEO"))
        assertTrue(edits[1].contains("ACTION_MOVE_VIDEO_BEFORE"))
    }

    @Test
    fun refreshFlushesPendingRemovalFirst() {
        val watch = scope.launch { pages.playlist("PL1").state.collect {} }
        try {
            editor.removeUndoable("PL1", trackB) { error("No error expected") }!!
            assertTrue(removeRequests().isEmpty())
            server.requests.clear()

            editor.refresh("PL1")
            awaitUntil("Removal and reload were not both sent") {
                server.requests.any { it.first == "edit" && "ACTION_REMOVE_VIDEO" in it.second } &&
                    server.requests.any { it.first == "browse" }
            }
            val removeIdx = server.requests.indexOfFirst { it.first == "edit" && "ACTION_REMOVE_VIDEO" in it.second }
            val browseIdx = server.requests.indexOfFirst { it.first == "browse" }
            assertTrue("Expected remove before reload, got ${server.requests.map { it.first }}", removeIdx < browseIdx)
        } finally {
            watch.cancel()
        }
    }

    @Test
    fun deleteFlushesPendingRemovalFirst() {
        editor.removeUndoable("PL1", trackB) { error("No error expected") }!!
        assertTrue(removeRequests().isEmpty())
        server.requests.clear()

        var finished = false
        editor.delete("PL1") { finished = true }
        awaitUntil("Delete did not finish") { finished }
        val removeIdx = server.requests.indexOfFirst { it.first == "edit" && "ACTION_REMOVE_VIDEO" in it.second }
        val deleteIdx = server.requests.indexOfFirst { it.first == "delete" }
        assertTrue(removeIdx >= 0)
        assertTrue(deleteIdx >= 0)
        assertTrue("Expected remove before delete, got ${server.requests.map { it.first }}", removeIdx < deleteIdx)
    }

    @Test
    fun missingTrackReturnsNull() {
        val missing = Track("missing", "Missing", setVideoId = "S999")
        assertNull(editor.removeUndoable("PL1", missing) {})
        assertNull(editor.removeAllUndoable("PL1", listOf(missing)) {})
    }
}
