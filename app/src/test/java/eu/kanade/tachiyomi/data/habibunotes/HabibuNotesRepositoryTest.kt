package eu.kanade.tachiyomi.data.habibunotes

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant

class HabibuNotesRepositoryTest {

    @Test
    fun `nested tree entries become a mixed immediate listing`() {
        val children = immediateChildren(
            listOf(
                HabibuNotesTreeNode("about/goadx/main.md", "blob"),
                HabibuNotesTreeNode("about/goadx/images/avatar.png", "blob"),
                HabibuNotesTreeNode("about/other.txt", "blob"),
            ),
            "about",
        )

        children.map { it.path to it.type } shouldBe listOf(
            "about/goadx" to "tree",
            "about/other.txt" to "blob",
        )
    }

    @Test
    fun `main markdown takes precedence over optional main text`() {
        val selected = selectMainDocument(
            listOf(
                HabibuNotesTreeNode("folder/main.txt", "blob"),
                HabibuNotesTreeNode("folder/main.md", "blob"),
            ),
        )

        selected?.path shouldBe "folder/main.md"
    }

    @Test
    fun `main text is used when markdown is absent`() {
        val selected = selectMainDocument(
            listOf(HabibuNotesTreeNode("folder/main.txt", "blob")),
        )

        selected?.path shouldBe "folder/main.txt"
    }

    @Test
    fun `first markdown image is identified for folder thumbnail`() {
        firstImageUrl("Intro\n\n![portrait](images/portrait.png)\n![next](second.png)") shouldBe "images/portrait.png"
    }

    @Test
    fun `listing puts newest additions first and unknown history last`() {
        val entries = listOf(
            entry("older.txt", "2024-01-01T00:00:00Z"),
            entry("newest", "2025-01-01T00:00:00Z"),
            entry("unknown", null),
        )

        sortNewestFirst(entries).map(HabibuNotesEntry::name) shouldBe listOf("newest", "older.txt", "unknown")
    }

    @Test
    fun `markdown file links reject unsafe schemes and parent traversal`() {
        val safe = sanitizeMarkdown(
            "[bad](javascript:alert(1)) [outside](../private.txt) ![image](../secret.png) [good](guide.md)",
            "notes/topic",
        )

        safe shouldBe "bad outside image [good](https://github.com/goADX/Habibu-Notes/blob/main/notes/topic/guide.md)"
    }

    private fun entry(name: String, createdAt: String?) = HabibuNotesEntry(
        name = name,
        path = name,
        isDirectory = false,
        createdAt = createdAt?.let(Instant::parse),
        thumbnailUrl = null,
        rawUrl = "https://raw.githubusercontent.com/goADX/Habibu-Notes/main/$name",
    )
}
