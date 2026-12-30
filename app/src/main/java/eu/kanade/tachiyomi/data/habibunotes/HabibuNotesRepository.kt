package eu.kanade.tachiyomi.data.habibunotes

import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okio.IOException
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

data class HabibuNotesFolder(
    val path: String,
    val mainContent: String?,
    val mainIsMarkdown: Boolean,
    val thumbnailUrl: String?,
    val entries: List<HabibuNotesEntry>,
)

data class HabibuNotesDocument(
    val name: String,
    val content: String,
    val isMarkdown: Boolean,
)

data class HabibuNotesEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val createdAt: Instant?,
    val thumbnailUrl: String?,
    val rawUrl: String,
)

internal data class HabibuNotesTreeNode(
    val path: String,
    val type: String,
)

class HabibuNotesRepository(
    private val network: NetworkHelper = Injekt.get(),
    private val json: Json = Injekt.get(),
) {
    private val folderCache = ConcurrentHashMap<String, HabibuNotesFolder>()
    private val historySemaphore = Semaphore(4)

    suspend fun getFolder(path: String, refresh: Boolean = false): HabibuNotesFolder {
        val safePath = normalizePath(path)
        if (!refresh) folderCache[safePath]?.let { return it }

        return withContext(Dispatchers.IO) {
            val tree = fetchTree()
            val children = immediateChildren(tree, safePath)
            val mainNode = selectMainDocument(children)
            val mainContent = mainNode?.let { fetchRaw(it.path) }
            val mainMarkdown = mainNode?.path?.endsWith(".md", ignoreCase = true) == true
            val mainImage = mainContent?.let { firstImageUrl(sanitizeMarkdown(it, safePath)) }
            val visibleChildren = children.filterNot { node ->
                node.type != "tree" && isMainDocumentName(node.path.substringAfterLast('/'))
            }

            val entries = coroutineScope {
                visibleChildren.map { child ->
                    async {
                        val createdAt = historySemaphore.withPermit { fetchCreatedAt(child.path) }
                        val thumbnailUrl = if (child.type == "tree") {
                            val nestedChildren = immediateChildren(tree, child.path)
                            selectMainDocument(nestedChildren)?.let { main ->
                                runCatching { fetchRaw(main.path) }
                                    .getOrNull()
                                    ?.let { firstImageUrl(sanitizeMarkdown(it, child.path)) }
                            }
                        } else {
                            null
                        }
                        HabibuNotesEntry(
                            name = child.path.substringAfterLast('/'),
                            path = child.path,
                            isDirectory = child.type == "tree",
                            createdAt = createdAt,
                            thumbnailUrl = thumbnailUrl,
                            rawUrl = rawUrl(child.path),
                        )
                    }
                }.map { it.await() }
            }

            HabibuNotesFolder(
                path = safePath,
                mainContent = mainContent?.let { if (mainMarkdown) sanitizeMarkdown(it, safePath) else it },
                mainIsMarkdown = mainMarkdown,
                thumbnailUrl = mainImage,
                entries = sortNewestFirst(entries),
            ).also { folderCache[safePath] = it }
        }
    }

    suspend fun getDocument(path: String): HabibuNotesDocument {
        val safePath = normalizePath(path)
        require(safePath.endsWith(".md", ignoreCase = true) || safePath.endsWith(".txt", ignoreCase = true))
        val content = withContext(Dispatchers.IO) { fetchRaw(safePath) }
        val markdown = safePath.endsWith(".md", ignoreCase = true)
        return HabibuNotesDocument(
            name = safePath.substringAfterLast('/'),
            content = if (markdown) sanitizeMarkdown(content, safePath.substringBeforeLast('/', "")) else content,
            isMarkdown = markdown,
        )
    }

    suspend fun refreshRemote() {
        folderCache.clear()
        withContext(Dispatchers.IO) { fetchTree() }
    }

    private fun fetchTree(): List<HabibuNotesTreeNode> {
        val element = getJson("$API_URL/git/trees/main?recursive=1")
        return element.jsonObject["tree"]?.jsonArray.orEmpty().mapNotNull { item ->
            val fields = item.jsonObject
            val path = fields["path"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val type = fields["type"]?.jsonPrimitive?.content ?: return@mapNotNull null
            HabibuNotesTreeNode(path, type)
        }
    }

    private suspend fun fetchCreatedAt(path: String): Instant? = try {
        val url = "$API_URL/commits".toHttpUrl().newBuilder()
            .addQueryParameter("path", path)
            .addQueryParameter("per_page", "100")
            .build()
        val firstPage = getJsonResponse(url)
        val commits = firstPage.body.jsonArray
        val lastPageUrl = firstPage.lastPageUrl
        val oldestPage = if (lastPageUrl != null) getJsonResponse(lastPageUrl).body.jsonArray else commits
        oldestPage.lastOrNull()?.let(::commitTimestamp)
    } catch (exception: CancellationException) {
        throw exception
    } catch (_: Exception) {
        null
    }

    private fun commitTimestamp(commit: JsonElement): Instant? {
        val fields = commit.jsonObject["commit"]?.jsonObject ?: return null
        val timestamp = fields["committer"]?.jsonObject?.get("date")?.jsonPrimitive?.content
            ?: fields["author"]?.jsonObject?.get("date")?.jsonPrimitive?.content
            ?: return null
        return runCatching { Instant.parse(timestamp) }.getOrNull()
    }

    private fun fetchRaw(path: String): String {
        val request = Request.Builder().url(rawUrl(path)).header("User-Agent", USER_AGENT).build()
        return network.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Habibu Notes file request failed (${response.code})")
            response.body?.string().orEmpty()
        }
    }

    private fun getJson(url: String): JsonElement = getJsonResponse(url.toHttpUrl()).body

    private fun getJsonResponse(url: HttpUrl): JsonResponse {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", USER_AGENT)
            .build()
        return network.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Habibu Notes request failed (${response.code})")
            val body = json.parseToJsonElement(response.body?.string().orEmpty())
            JsonResponse(body, response.lastPageUrl())
        }
    }

    private fun Response.lastPageUrl(): HttpUrl? {
        val lastLink = Regex("""<([^>]+)>;\s*rel="last"""").find(header("Link").orEmpty())
            ?.groupValues
            ?.get(1)
            ?.toHttpUrlOrNull()
            ?: return null
        return lastLink.takeIf {
            it.isHttps && it.host == API_HOST && it.encodedPath == "$API_PATH/commits"
        }
    }

    private fun rawUrl(path: String): String = RAW_BASE.toHttpUrl().newBuilder()
        .addPathSegments(normalizePath(path))
        .build()
        .toString()

    private data class JsonResponse(
        val body: JsonElement,
        val lastPageUrl: HttpUrl?,
    )

    private fun normalizePath(path: String): String {
        require(!path.startsWith('/') && '\\' !in path)
        val parts = path.split('/').filter(String::isNotEmpty)
        require(parts.none { it == "." || it == ".." })
        return parts.joinToString("/")
    }

    private companion object {
        const val API_HOST = "api.github.com"
        const val API_PATH = "/repos/goADX/Habibu-Notes"
        const val API_URL = "https://$API_HOST$API_PATH"
        const val RAW_BASE = "https://raw.githubusercontent.com/goADX/Habibu-Notes/main/"
        const val USER_AGENT = "Anikku-HabibuNotes"
    }
}

internal fun immediateChildren(tree: List<HabibuNotesTreeNode>, parentPath: String): List<HabibuNotesTreeNode> {
    val prefix = if (parentPath.isEmpty()) "" else "$parentPath/"
    return tree.asSequence()
        .filter { it.path.startsWith(prefix) && it.path != parentPath }
        .mapNotNull { node ->
            val remainder = node.path.removePrefix(prefix)
            if (remainder.isEmpty()) return@mapNotNull null
            val firstSegment = remainder.substringBefore('/')
            val childPath = prefix + firstSegment
            val isDirectory = '/' in remainder || node.type == "tree"
            HabibuNotesTreeNode(childPath, if (isDirectory) "tree" else node.type)
        }
        .distinctBy(HabibuNotesTreeNode::path)
        .toList()
}

internal fun selectMainDocument(children: List<HabibuNotesTreeNode>): HabibuNotesTreeNode? =
    children
        .filterNot { it.type == "tree" }
        .firstOrNull { it.path.substringAfterLast('/').equals("main.md", ignoreCase = true) }
        ?: children
            .filterNot { it.type == "tree" }
            .firstOrNull { it.path.substringAfterLast('/').equals("main.txt", ignoreCase = true) }

internal fun sortNewestFirst(entries: List<HabibuNotesEntry>): List<HabibuNotesEntry> =
    entries.sortedWith { first, second ->
        val chronology = when {
            first.createdAt == null && second.createdAt == null -> 0
            first.createdAt == null -> 1
            second.createdAt == null -> -1
            else -> second.createdAt.compareTo(first.createdAt)
        }
        if (chronology != 0) chronology else first.name.compareTo(second.name, ignoreCase = true)
    }

internal fun firstImageUrl(markdown: String): String? =
    Regex("""!\[[^]]*]\(\s*<?([^)>\s]+)""")
        .find(markdown)
        ?.groupValues
        ?.get(1)

internal fun sanitizeMarkdown(markdown: String, parentPath: String): String =
    Regex("""(!?\[([^]]*)]\()((?:[^()]|\([^()]*\))*)(\))""").replace(markdown) { match ->
        val image = match.groupValues[1].startsWith("!")
        val label = match.groupValues[2]
        val destination = match.groupValues[3].trim().removeSurrounding("<", ">").substringBefore(' ')
        val safeDestination = safeMarkdownDestination(destination, parentPath, image)
        if (safeDestination == null) {
            label
        } else {
            "${if (image) "!" else ""}[$label]($safeDestination)"
        }
    }

private fun safeMarkdownDestination(destination: String, parentPath: String, image: Boolean): String? {
    destination.toHttpUrlOrNull()?.let { url ->
        return url.toString().takeIf { url.isHttps }
    }
    if (Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""").containsMatchIn(destination)) return null
    if (destination.startsWith('#')) return destination
    if (destination.startsWith('/') || '\\' in destination) return null

    val path = destination.substringBefore('?').substringBefore('#')
    val segments = (parentPath.split('/').filter(String::isNotEmpty) + path.split('/'))
    if (segments.any { it == ".." }) return null
    val normalized = segments.filterNot { it.isEmpty() || it == "." }.joinToString("/")
    if (normalized.isEmpty()) return null
    val base = if (image) {
        "https://raw.githubusercontent.com/goADX/Habibu-Notes/main/"
    } else {
        "https://github.com/goADX/Habibu-Notes/blob/main/"
    }
    return base.toHttpUrl().newBuilder().addPathSegments(normalized).build().toString()
}

private fun isMainDocumentName(name: String): Boolean =
    name.equals("main.md", ignoreCase = true) || name.equals("main.txt", ignoreCase = true)
