package eu.kanade.tachiyomi.ui.habibunotes

import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.manga.components.MarkdownRender
import eu.kanade.tachiyomi.data.habibunotes.HabibuNotesDocument
import eu.kanade.tachiyomi.data.habibunotes.HabibuNotesEntry
import eu.kanade.tachiyomi.data.habibunotes.HabibuNotesFolder
import eu.kanade.tachiyomi.data.habibunotes.HabibuNotesRepository
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.i18n.hab.HBR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import tachiyomi.core.common.i18n.stringResource as contextStringResource

private const val ABOUT_PATH = "about"
const val ANIME_RELATION_PATH = "Anime&Managa order and relation"

class HabibuNotesScreen(
    private val path: String,
    private val document: Boolean = false,
) : Screen {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { HabibuNotesScreenModel(path, document) }
        val state by screenModel.state.collectAsState()
        var selectedAttachment by remember { mutableStateOf<HabibuNotesEntry?>(null) }
        val context = LocalContext.current

        Scaffold(
            topBar = {
                AppBar(
                    title = when {
                        document -> path.substringAfterLast('/')
                        path == ABOUT_PATH -> stringResource(HBR.strings.habibu_notes_about_developers)
                        path == ANIME_RELATION_PATH -> stringResource(HBR.strings.habibu_notes_relation_title)
                        else -> path.substringAfterLast('/').ifEmpty { stringResource(HBR.strings.habibu_notes_relation_title) }
                    },
                    navigateUp = { navigator.pop() },
                    actions = {
                        AppBarActions(
                            persistentListOf(
                                AppBar.Action(
                                    title = stringResource(HBR.strings.habibu_notes_refresh),
                                    icon = Icons.Outlined.Refresh,
                                    onClick = { screenModel.load(refresh = true) },
                                ),
                            ),
                        )
                    },
                )
            },
        ) { contentPadding ->
            when {
                state.isLoading && state.folder == null && state.document == null -> LoadingScreen(Modifier.padding(contentPadding))
                state.hasError && state.folder == null && state.document == null -> {
                    TextButton(
                        onClick = { screenModel.load(refresh = true) },
                        modifier = Modifier.padding(contentPadding),
                    ) {
                        Text(stringResource(HBR.strings.habibu_notes_load_error))
                    }
                }
                else -> {
                    PullRefresh(
                        refreshing = state.isRefreshing,
                        enabled = !state.isLoading,
                        onRefresh = { screenModel.load(refresh = true) },
                        indicatorPadding = contentPadding,
                    ) {
                        ScrollbarLazyColumn(
                            contentPadding = contentPadding,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            state.document?.let { item { DocumentContent(it) } }
                            state.folder?.let { folder ->
                                folder.mainContent?.let { content ->
                                    item {
                                        if (folder.mainIsMarkdown) {
                                            MarkdownRender(
                                                content = content,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                            )
                                        } else {
                                            Text(
                                                text = content,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                            )
                                        }
                                    }
                                    item { HorizontalDivider() }
                                }
                                if (folder.entries.isEmpty() && folder.mainContent == null) {
                                    item {
                                        Text(
                                            text = stringResource(HBR.strings.habibu_notes_empty),
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    }
                                }
                                items(folder.entries, key = HabibuNotesEntry::path) { entry ->
                                    ListItem(
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            when {
                                                entry.isDirectory -> navigator.push(HabibuNotesScreen(entry.path))
                                                isTextDocument(entry.path) -> navigator.push(
                                                    HabibuNotesScreen(entry.path, document = true),
                                                )
                                                else -> selectedAttachment = entry
                                            }
                                        },
                                        headlineContent = { Text(entry.name) },
                                        leadingContent = {
                                            if (entry.thumbnailUrl != null) {
                                                AsyncImage(
                                                    model = entry.thumbnailUrl,
                                                    contentDescription = entry.name,
                                                    modifier = Modifier.size(64.dp),
                                                    contentScale = ContentScale.Crop,
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = when {
                                                        entry.isDirectory -> Icons.Outlined.Folder
                                                        isTextDocument(entry.path) -> Icons.AutoMirrored.Outlined.InsertDriveFile
                                                        else -> Icons.Outlined.AttachFile
                                                    },
                                                    contentDescription = null,
                                                    modifier = Modifier.size(32.dp),
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        selectedAttachment?.let { entry ->
            AlertDialog(
                onDismissRequest = { selectedAttachment = null },
                title = { Text(entry.name) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            selectedAttachment = null
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(entry.rawUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.onFailure {
                                Toast.makeText(
                                    context,
                                    context.contextStringResource(HBR.strings.habibu_notes_open_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    ) {
                        Text(stringResource(HBR.strings.habibu_notes_open_external))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            selectedAttachment = null
                            val request = DownloadManager.Request(Uri.parse(entry.rawUrl))
                                .setTitle(entry.name)
                                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                            context.getSystemService(DownloadManager::class.java).enqueue(request)
                            Toast.makeText(
                                context,
                                context.contextStringResource(HBR.strings.habibu_notes_download_started),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ) {
                        Text(stringResource(HBR.strings.habibu_notes_download))
                    }
                },
            )
        }
    }
}

@Composable
private fun DocumentContent(document: HabibuNotesDocument) {
    if (document.isMarkdown) {
        MarkdownRender(
            content = document.content,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    } else {
        Text(
            text = document.content,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

private fun isTextDocument(path: String): Boolean =
    path.endsWith(".md", ignoreCase = true) || path.endsWith(".txt", ignoreCase = true)

private class HabibuNotesScreenModel(
    private val path: String,
    private val documentPath: Boolean,
    private val repository: HabibuNotesRepository = Injekt.get(),
) : StateScreenModel<HabibuNotesScreenModel.State>(State()) {

    init {
        load()
    }

    fun load(refresh: Boolean = false) {
        screenModelScope.launch {
            mutableState.update {
                it.copy(
                    isLoading = it.folder == null && it.document == null,
                    isRefreshing = refresh,
                    hasError = false,
                )
            }
            try {
                val folder = if (documentPath) null else repository.getFolder(path, refresh)
                val document = if (documentPath) repository.getDocument(path) else null
                mutableState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        folder = folder,
                        document = document,
                        hasError = false,
                    )
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                mutableState.update { it.copy(isLoading = false, isRefreshing = false, hasError = true) }
            }
        }
    }

    data class State(
        val isLoading: Boolean = true,
        val isRefreshing: Boolean = false,
        val hasError: Boolean = false,
        val folder: HabibuNotesFolder? = null,
        val document: HabibuNotesDocument? = null,
    )
}
