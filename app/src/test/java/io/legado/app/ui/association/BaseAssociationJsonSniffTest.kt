package io.legado.app.ui.association

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.StringReader

class BaseAssociationJsonSniffTest {

    @Test
    fun `sniffJsonAssociationType reads only first object in large array`() {
        val json = """
            [
              {
                "bookSourceName": "源1",
                "bookSourceUrl": "https://a.example.com",
                "ruleSearch": {"bookList": "//div"}
              },
              {
                "invalid": [1, 2, 3
        """.trimIndent()

        assertEquals("bookSource", sniffJsonAssociationType(StringReader(json)))
    }

    @Test
    fun `sniffJsonAssociationType recognizes remote sourceUrls manifest and other types`() {
        assertEquals(
            "bookSource",
            sniffJsonAssociationType(StringReader("""{"sourceUrls":["https://a.example.com/s.json"]}""")),
        )
        assertEquals(
            "rssSource",
            sniffJsonAssociationType(StringReader("""[{"sourceUrl":"https://rss.example.com"}]""")),
        )
        assertEquals(
            "replaceRule",
            sniffJsonAssociationType(StringReader("""{"pattern":"abc","replacement":"def"}""")),
        )
        assertEquals(
            "theme",
            sniffJsonAssociationType(StringReader("""{"themeName":"demo"}""")),
        )
        assertEquals(
            "dictRule",
            sniffJsonAssociationType(StringReader("""{"showRule":"x"}""")),
        )
        assertEquals(
            "txtRule",
            sniffJsonAssociationType(StringReader("""{"name":"n","rule":"r"}""")),
        )
        assertEquals(
            "httpTts",
            sniffJsonAssociationType(StringReader("""{"name":"n","url":"https://tts.example.com"}""")),
        )
    }

    @Test
    fun `sniffJsonAssociationType returns null for invalid or unknown payloads`() {
        assertNull(sniffJsonAssociationType(StringReader("not json")))
        assertNull(sniffJsonAssociationType(StringReader("[]")))
        assertNull(sniffJsonAssociationType(StringReader("""{"foo":"bar"}""")))
    }
}
