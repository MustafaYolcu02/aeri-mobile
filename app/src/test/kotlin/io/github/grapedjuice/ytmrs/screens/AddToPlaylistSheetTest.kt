package io.github.grapedjuice.ytmrs.screens

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.grapedjuice.ytmrs.R
import io.github.grapedjuice.ytmrs.innertube.Card
import io.github.grapedjuice.ytmrs.innertube.InnerTube
import io.github.grapedjuice.ytmrs.innertube.ItemKind
import io.github.grapedjuice.ytmrs.innertube.Session
import io.github.grapedjuice.ytmrs.innertube.Target
import io.github.grapedjuice.ytmrs.innertube.Track
import io.github.grapedjuice.ytmrs.ui.AddToPlaylistSheet
import io.github.grapedjuice.ytmrs.ui.Load
import io.github.grapedjuice.ytmrs.ui.LocalUi
import io.github.grapedjuice.ytmrs.ui.PageData
import io.github.grapedjuice.ytmrs.ui.PlaylistChoice
import io.github.grapedjuice.ytmrs.ui.PlaylistEditor
import io.github.grapedjuice.ytmrs.ui.RemoteLibrary
import io.github.grapedjuice.ytmrs.ui.Sheet
import io.github.grapedjuice.ytmrs.ui.Ui
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Membership checkmarks, uncheck-to-remove, and mixed playlist edits in [AddToPlaylistSheet]. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = PHONE)
class AddToPlaylistSheetTest : OfflineScreens() {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val songA = Track("a", "Paper Kite Parade")
    private val songB = Track("b", "Teapot Weather")

    private fun checkbox(name: String) = screen.onNodeWithContentDescription(context.getString(R.string.pick_playlist, name))

    private fun localIds(id: String): List<String> = model.library.playlists.get(id)?.tracks.orEmpty().map { it.id }

    @Test
    fun localPlaylistsContainingAllTracksStartCheckedAndSaveAppliesAddsAndRemovals() {
        app(signedIn = false, downloads = false)
        val evening = model.library.playlists.create("Evening")
        val partial = model.library.playlists.create("Partial", listOf(songA))
        val morning = model.library.playlists.create("Morning", listOf(songA, songB))
        lateinit var ui: Ui
        var finished = 0
        show {
            ui = LocalUi.current
            Column { AddToPlaylistSheet(ui, listOf(songA, songB)) }
        }
        ui.addToPlaylist(listOf(songA, songB)) { finished++ }
        settle()

        // Only the playlist holding both songs starts checked; nothing has changed yet.
        checkbox("Morning").assertIsOn()
        checkbox("Partial").assertIsOff()
        checkbox("Evening").assertIsOff()
        screen.onNodeWithText(string(R.string.save)).assertDoesNotExist()
        screen.onNodeWithText(context.resources.getQuantityString(R.plurals.add_to_n_playlists, 1, 1)).assertDoesNotExist()

        // Tapping an already-checked row toggles it off instead of quick-adding, and offers Save.
        screen.onNodeWithText("Morning").performClick()
        settle()
        checkbox("Morning").assertIsOff()
        screen.onNodeWithText(string(R.string.save)).assertExists()

        // Putting it back restores the unchanged state and hides Save.
        screen.onNodeWithText("Morning").performClick()
        settle()
        checkbox("Morning").assertIsOn()
        screen.onNodeWithText(string(R.string.save)).assertDoesNotExist()

        // Checking an unchecked playlist alone shows "Add to 1 playlist" (not 2).
        checkbox("Partial").performClick()
        settle()
        checkbox("Partial").assertIsOn()
        screen.onNodeWithText(context.resources.getQuantityString(R.plurals.add_to_n_playlists, 1, 1)).assertExists()

        // Also unchecking Morning turns the confirm button into Save, applying both changes together.
        checkbox("Morning").performClick()
        settle()
        screen.onNodeWithText(string(R.string.save)).performClick()
        settle()

        assertEquals(Sheet.None, ui.sheet)
        assertEquals(1, finished)
        assertEquals(emptyList<String>(), localIds(morning))
        assertEquals(listOf("a", "b"), localIds(partial))
        assertEquals(emptyList<String>(), localIds(evening))
        assertEquals(string(R.string.toast_playlists_updated), ui.toast?.text)
    }

    @Test
    fun quickAddStillWorksOnUncheckedRowAndRemoveOnlyToastsMatchPlaylistAndSongCounts() {
        app(signedIn = false, downloads = false)
        val third = model.library.playlists.create("Third")
        val second = model.library.playlists.create("Second", listOf(songA, songB))
        val first = model.library.playlists.create("First", listOf(songA, songB))
        lateinit var ui: Ui
        show {
            ui = LocalUi.current
            Column { if (ui.sheet == Sheet.AddTo) AddToPlaylistSheet(ui, ui.addTracks) }
        }

        // With First and Second pre-checked and no changes yet, tapping Third quick-adds at once.
        ui.addToPlaylist(songA)
        settle()
        checkbox("First").assertIsOn()
        checkbox("Second").assertIsOn()
        checkbox("Third").assertIsOff()
        screen.onNodeWithText("Third").performClick()
        settle()
        assertEquals(Sheet.None, ui.sheet)
        assertEquals(listOf("a"), localIds(third))
        assertEquals(listOf("a", "b"), localIds(first))
        assertEquals(context.getString(R.string.toast_added_to_playlist, "Third"), ui.toast?.text)

        // Removing 1 song from 1 playlist says "Removed from Third".
        ui.addToPlaylist(songA)
        settle()
        checkbox("Third").assertIsOn()
        screen.onNodeWithText("Third").performClick()
        settle()
        screen.onNodeWithText(string(R.string.save)).performClick()
        settle()
        assertEquals(emptyList<String>(), localIds(third))
        assertEquals(context.getString(R.string.toast_removed_from_playlist, "Third"), ui.toast?.text)

        // Removing 2 songs from 1 playlist says "Removed 2 songs from First".
        ui.addToPlaylist(listOf(songA, songB))
        settle()
        checkbox("First").performClick()
        settle()
        screen.onNodeWithText(string(R.string.save)).performClick()
        settle()
        assertEquals(emptyList<String>(), localIds(first))
        assertEquals(context.resources.getQuantityString(R.plurals.toast_n_removed, 2, 2, "First"), ui.toast?.text)

        // Removing from 2 playlists says "Removed from 2 playlists".
        model.library.playlists.add(first, songA)
        ui.addToPlaylist(songA)
        settle()
        checkbox("First").performClick()
        checkbox("Second").performClick()
        settle()
        screen.onNodeWithText(string(R.string.save)).performClick()
        settle()
        assertEquals(emptyList<String>(), localIds(first))
        assertEquals(listOf("b"), localIds(second))
        assertEquals(context.resources.getQuantityString(R.plurals.toast_removed_from_playlists, 2, 2), ui.toast?.text)
    }

    @Test
    fun asyncRemoteMembershipPreservesTouchedChoicesAndFallsBackCleanlyOnFailure() {
        app(signedIn = true, downloads = false)
        val arrive = CountDownLatch(1)
        var failMembership = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val answer = when {
                req.url.encodedPath.endsWith("/get_add_to_playlist") -> {
                    arrive.await(5, TimeUnit.SECONDS)
                    if (failMembership) throw ConnectException("offline")
                    """{"contents":[{"addToPlaylistRenderer":{"playlists":[
                        {"playlistAddToOptionRenderer":{"playlistId":"VLPL1","containsSelectedVideos":"ALL"}},
                        {"playlistAddToOptionRenderer":{"playlistId":"PL2","containsSelectedVideos":"NONE"}},
                        {"playlistAddToOptionRenderer":{"playlistId":"PL3","containsSelectedVideos":"ALL"}}
                    ]}}]}"""
                }
                else -> """{"INNERTUBE_CONTEXT_GL":"US","VISITOR_DATA":"V","INNERTUBE_CLIENT_VERSION":"1.0"}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(answer.toResponseBody("text/plain".toMediaType())).build()
        }.build()
        val api = InnerTube(client).apply { account = Session(cookie = "SAPISID=made-up", visitorData = "V") }
        field(model.library, "api").set(model.library, api)
        val cards = listOf(
            Card("Road Trip", "", emptyList(), Target.Playlist("VLPL1"), round = false, kind = ItemKind.Playlist),
            Card("Late Shift", "", emptyList(), Target.Playlist("PL2"), round = false, kind = ItemKind.Playlist),
            Card("Study", "", emptyList(), Target.Playlist("PL3"), round = false, kind = ItemKind.Playlist),
        )
        flow<RemoteLibrary>(model.library, "_remote").value = RemoteLibrary(playlists = Load.Ready(cards))

        lateinit var ui: Ui
        try {
            show {
                ui = LocalUi.current
                Column { if (ui.sheet == Sheet.AddTo) AddToPlaylistSheet(ui, ui.addTracks) }
            }
            ui.addToPlaylist(songA)
            settle()

            // Before the network answers, nothing blocks and every box starts unchecked.
            checkbox("Road Trip").assertIsOff()
            checkbox("Late Shift").assertIsOff()
            checkbox("Study").assertIsOff()

            // The listener checks Late Shift (PL2), and checks then unchecks Road Trip (VLPL1).
            checkbox("Late Shift").performClick()
            checkbox("Road Trip").performClick()
            checkbox("Road Trip").performClick()
            settle()
            checkbox("Late Shift").assertIsOn()
            checkbox("Road Trip").assertIsOff()

            // When membership arrives (PL1 and PL3 contain the song), untouched Study turns on,
            // while touched Road Trip stays off (now a removal) and Late Shift stays on (an add).
            arrive.countDown()
            until("Membership did not arrive") {
                settle()
                runCatching { checkbox("Study").assertIsOn() }.isSuccess
            }
            checkbox("Road Trip").assertIsOff()
            checkbox("Late Shift").assertIsOn()
            checkbox("Study").assertIsOn()
            screen.onNodeWithText(string(R.string.save)).assertExists()

            // A failing membership request leaves the sheet interactive with every box unchecked.
            failMembership = true
            ui.addToPlaylist(songB)
            settle()
            checkbox("Road Trip").assertIsOff()
            checkbox("Late Shift").assertIsOff()
            checkbox("Study").assertIsOff()
        } finally {
            arrive.countDown()
        }
    }

    @Test
    fun remotePlaylistChangesUpdateLoadedPagesOptimisticallyRevertOnRefusalAndHandleClosedPages() {
        app(signedIn = true, downloads = false)
        val edits = CopyOnWriteArrayList<String>()
        val pagesAsked = CopyOnWriteArrayList<String>()
        var failEdits = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = req.body?.let { b -> Buffer().also(b::writeTo).readUtf8() }.orEmpty()
            val answer = when {
                req.url.encodedPath.endsWith("/browse") -> {
                    pagesAsked += body
                    """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
                        {"musicEditablePlaylistDetailHeaderRenderer":{"header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Open"}]},"secondSubtitle":{"runs":[{"text":"3 songs"}]}}}}}
                    ]}}}}],"secondaryContents":{"sectionListRenderer":{"contents":[{"musicPlaylistShelfRenderer":{"contents":[
                        {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"a","playlistSetVideoId":"S1"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"A1"}]}}}]}},
                        {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"b","playlistSetVideoId":"S2"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"B"}]}}}]}},
                        {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"a","playlistSetVideoId":"S3"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"A2"}]}}}]}}
                    ]}}]}}}}}"""
                }
                req.url.encodedPath.endsWith("/edit_playlist") -> {
                    edits += body
                    if (failEdits) """{"status":"STATUS_FAILED"}""" else """{"status":"STATUS_SUCCEEDED"}"""
                }
                else -> """{"INNERTUBE_CONTEXT_GL":"US","VISITOR_DATA":"V","INNERTUBE_CLIENT_VERSION":"1.0"}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(answer.toResponseBody("text/plain".toMediaType())).build()
        }.build()
        val api = InnerTube(client).apply { account = Session(cookie = "SAPISID=made-up", visitorData = "V") }
        field(model.library, "api").set(model.library, api)
        field(model.library, "scope").set(model.library, scope)
        val pages = PageData(api, scope) { "US" }
        val editor = PlaylistEditor(api, scope, pages, model.library)
        try {
            until("Open page did not load") { pages.playlist("PLopen").state.value is Load.Ready }
            assertEquals(1, pagesAsked.size)

            val openChoice = PlaylistChoice("VLPLopen", "Open", local = false)
            val closedChoice = PlaylistChoice("VLPLclosed", "Closed", local = false)
            val addedChoice = PlaylistChoice("PLadded", "Added", local = false)

            // Refused removal on an open playlist puts both duplicate entries and the count back.
            failEdits = true
            val toasts = mutableListOf<String>()
            // Song opened from outside the playlist has no setVideoId, yet matches both S1 and S3.
            model.library.applyPlaylistChanges(
                toAdd = emptyList(),
                toRemove = listOf(openChoice),
                tracks = listOf(Track("a", "A")),
                removeRemote = editor::planRemoveSongs,
                done = toasts::add,
            )
            until("Refused edit did not finish") { toasts.size == 1 }
            val reverted = (pages.playlist("PLopen").state.value as Load.Ready).value
            assertEquals(listOf("S1", "S2", "S3"), reverted.items.map { it.setVideoId })
            assertEquals(3L, reverted.head.count)
            assertEquals(string(R.string.error_generic), toasts.single())

            // Confirmed add + remove updates the open page in place and removes by videoId on closed playlists without loading them.
            failEdits = false
            edits.clear()
            toasts.clear()
            model.library.applyPlaylistChanges(
                toAdd = listOf(addedChoice),
                toRemove = listOf(openChoice, closedChoice),
                tracks = listOf(Track("a", "A")),
                removeRemote = editor::planRemoveSongs,
                onAdded = { editor.refresh(it.id) },
                done = toasts::add,
            )
            until("Edits did not finish") { toasts.size == 1 }

            val updated = (pages.playlist("PLopen").state.value as Load.Ready).value
            assertEquals(listOf("S2"), updated.items.map { it.setVideoId })
            assertEquals(1L, updated.head.count)
            // Closed playlist was never fetched via /browse.
            assertEquals(1, pagesAsked.size)
            assertNull(pages.loadedPlaylist("PLclosed"))
            assertEquals(3, edits.size)
            assertTrue(edits[0].contains(""""playlistId":"PLadded"""") && edits[0].contains("ACTION_ADD_VIDEO"))
            assertTrue(edits[1].contains(""""playlistId":"PLopen"""") && edits[1].contains("ACTION_REMOVE_VIDEO_BY_VIDEO_ID"))
            assertTrue(edits[2].contains(""""playlistId":"PLclosed"""") && edits[2].contains("ACTION_REMOVE_VIDEO_BY_VIDEO_ID"))
            assertEquals(string(R.string.toast_playlists_updated), toasts.single())
        } finally {
            scope.cancel()
        }
    }
}
