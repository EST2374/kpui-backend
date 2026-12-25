package dev.kpui.backend.feedback

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a report's text looks like in the issue; `|` stands for the zero-width space. */
class QuietTextTest {
    private fun quiet(text: String): String = Feedback.quiet(text).replace('\u200B', '|')

    @Test
    fun nobodyIsMentioned() {
        assertEquals("@|octocat and @|octo-org/everyone", quiet("@octocat and @octo-org/everyone"))
        assertEquals("octo-org/example@|7fd1a60b01f91b314f59955a4e4d4e80d8edf11d", quiet("octo-org/example@7fd1a60b01f91b314f59955a4e4d4e80d8edf11d"))
    }

    @Test
    fun noIssueIsReferredTo() {
        assertEquals("fixes #|1, octo-org/example#|23, GH-|4 and gh-|5", quiet("fixes #1, octo-org/example#23, GH-4 and gh-5"))
    }

    @Test
    fun addressesOnGitHubLeaveNoReference() {
        val target = "https://redirect.github.com/octo-org/example/issues/1"
        for (host in listOf("github.com", "www.github.com", "GitHub.com", "redirect.github.com")) {
            assertEquals(target, quiet("https://$host/octo-org/example/issues/1"))
        }
        assertEquals("see redirect.github.com/octo-org/example/pull/1.", quiet("see github.com/octo-org/example/pull/1."))
        assertEquals("_redirect.github.com/o/r/issues/1_ *redirect.github.com*", quiet("_www.github.com/o/r/issues/1_ *github.com*"))
        assertEquals("https:|//git%68ub.com/o/r/issues/1", quiet("https://git%68ub.com/o/r/issues/1"))
        assertEquals("https:|//\uFF47ithub.com/o/r/issues/1", quiet("https://\uFF47ithub.com/o/r/issues/1"))
    }

    @Test
    fun markdownAndHtmlHideNothing() {
        assertEquals("[x]|(https://redirect.github.com/o/r/issues/1)", quiet("""[x](https://github\.com/o/r/issues/1)"""))
        assertEquals("[x]|[r] [r]|: //redirect.github.com/o/r/issues/1", quiet("""[x][r] [r]: //www\.github.com/o/r/issues/1"""))
        assertEquals("""<|a href="//github&|#|46;com/o/r/issues/1">x<|/a>""", quiet("""<a href="//github&#46;com/o/r/issues/1">x</a>"""))
        assertEquals("o/r&|num;1 o/r&|#x23;1 &|commat;octocat", quiet("o/r&num;1 o/r&#x23;1 &commat;octocat"))
        assertEquals("o/r#<|b><|/b>1", quiet("o/r#<b></b>1"))
    }

    @Test
    fun ordinaryTextStaysAsItIs() {
        for (text in listOf(
            "Der Knopf \"+\" tut nichts, bei < 5 Notizen & > 9.",
            "# Wish\n- [ ] bigger text\n- I <3 it, 1 & 2",
            "https://example.org/page?a=1&b=2#top and https://docs.github.com/en",
            "notgithub.com, github.community, GitHub",
            "crash 7fd1a60b01f91b31",
        )) {
            assertEquals(text, quiet(text))
        }
    }

    @Test
    fun aTitleIsCutByWhatIsSeen() {
        val title = Feedback.title("Maps", "Bug", "#1 ".repeat(40))
        assertEquals("[Maps] Bug: " + "#1 ".repeat(20).take(59).trimEnd() + "…", title.replace("\u200B", ""))
        assertEquals(false, Regex("#[0-9]").containsMatchIn(title))
    }
}
