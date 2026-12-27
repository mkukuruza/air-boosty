package local.tv.client

import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionTest {
    private fun blog(n: Int) = Card("b$n", "Studio $n", "", "b$n", "", 0, Access.OPEN, Kind.CHANNEL, 0)

    @Test fun readsAllPagesWithoutDuplicatingBlogs() {
        val paths = mutableListOf<String>()
        val channels = subscriptionPages { path ->
            paths.add(path)
            when (paths.size) {
                1 -> Page("100", (1..100).map(::blog))
                2 -> Page("", (100..150).map(::blog))
                else -> error("Unexpected page")
            }
        }
        assertEquals(listOf(0, 100).map { "v1/user/subscriptions?limit=100&with_follow=true&offset=$it" }, paths)
        assertEquals((1..150).map(::blog), channels)
    }

    @Test fun repeatedOffsetStopsEvenWhenTheServerReturnsTheFirstPageAgain() {
        var reads = 0
        val channels = subscriptionPages {
            check(++reads <= 2)
            Page("1", listOf(blog(1)))
        }
        assertEquals(2, reads)
        assertEquals(listOf(blog(1)), channels)
    }
}
