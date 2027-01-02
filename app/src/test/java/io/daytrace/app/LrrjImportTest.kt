package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LrrjImportTest {
    @Test fun parsesSyntheticEntry() {
        val e = parseLrrjMarkdown(
            "---\nid: \"42\"\ndate: \"2026-01-02T03:04:05+08:00\"\n" +
                "images: [\"../images/42_1.jpg\"]\n---\n\n合成正文\n")
        assertEquals("42", e.sourceId)
        assertEquals(listOf("../images/42_1.jpg"), e.images)
        assertEquals("合成正文", e.body)
    }

    @Test fun deterministicIdsAreIdempotent() {
        assertEquals(lrrjUuid("entry", "42"), lrrjUuid("entry", "42"))
        assert(lrrjUuid("entry", "42") != lrrjUuid("photo", "42"))
    }

    @Test fun rejectsBadInput() {
        assertThrows(Exception::class.java) { parseLrrjMarkdown("no frontmatter") }
        assertThrows(Exception::class.java) {
            parseLrrjMarkdown("---\nid: \"1\"\ndate: \"bad\"\n---\nx")
        }
        assertThrows(Exception::class.java) {
            parseLrrjMarkdown(
                "---\nid: \"1\"\ndate: \"2026-01-02T03:04:05+08:00\"\n" +
                    "images: [\"../secret.jpg\"]\n---\nx")
        }
    }
}
