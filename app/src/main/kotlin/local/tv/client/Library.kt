package local.tv.client

import java.net.URLEncoder
import java.io.IOException

internal enum class Gate(val label: String) { ALL("Все публикации"), OPEN("Доступные"), PURCHASED("Купленные") }
internal data class Filter(
    val search: String = "", val gate: Gate = Gate.OPEN, val oldest: Boolean = false,
    val tags: List<Tag> = emptyList(), val from: Long? = null, val until: Long? = null
) {
    val active get() = gate!=Gate.OPEN || tags.isNotEmpty() || search.isNotBlank() || oldest || from!=null || until!=null
    fun parameters(channel: Boolean, cursor: String, limit: Int): String {
        val kind = if (channel) "is_only_allowed" else "only_allowed"
        val items = linkedMapOf(
            "limit" to limit.toString(), "comments_limit" to "0", "reply_limit" to "0",
            kind to (gate==Gate.OPEN).toString(), "only_bought" to (gate==Gate.PURCHASED).toString()
        )
        if (cursor.isNotEmpty()) items["offset"]=cursor
        if (search.isNotBlank()) items["search_query"]=search
        else if (channel && oldest) items["order"]="asc"
        from?.let { items["from_ts"]=it.toString() }
        until?.let { items["to_ts"]=it.toString() }
        if (tags.isNotEmpty()) items["tags_ids"]=tags.joinToString(",") {it.id}
        return form(items)
    }
}
internal fun escape(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
internal fun form(items: Map<String,String>) = items.entries.joinToString("&") { "${it.key}=${escape(it.value)}" }
internal fun segment(value: String): String {
    if (value.isBlank() || value == "." || value == ".." || value.length > 512) throw Gone()
    return escape(value)
}

// The personal feed is newest-first on the server. Bisect *time*, never reverse just one server
// page. A cursor always starts after a fully consumed inclusive interval, even when dates tie.
internal fun chronological(
    filter: Filter, cursor:String, now: Long, read:(Filter,String,Int)->Page
): Page {
    val start = filter.from ?: 1L
    val end = minOf(filter.until ?: now, now)
    var low = cursor.toLongOrNull()?.coerceAtLeast(start) ?: start
    if (low>end) return Page("",emptyList())
    var high = end
    fun window(a:Long,b:Long) = filter.copy(from=a,until=b,oldest=false)
    var page = read(window(low,high),"",30)
    if (page.cards.isEmpty() && page.next.isEmpty()) return page
    while (page.next.isNotEmpty() && low<high) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val mid = low + (high-low)/2
        val early = read(window(low,mid),"",30)
        if (early.cards.isEmpty() && early.next.isEmpty()) {
            low = mid+1
            // A complete upper half may now fit on one response.
            page=read(window(low,high),"",30)
        } else {
            high = mid
            page = early
        }
    }
    val result=linkedMapOf<String,Card>()
    val cursors=hashSetOf<String>()
    while (true) {
        for (item in page.cards) {
            if (item.created in low..high) result[item.key]=item
        }
        if (page.next.isEmpty()) break
        if (!cursors.add(page.next) || cursors.size>100) throw IOException("Bad feed cursor")
        page=read(window(low,high),page.next,30)
    }
    if (result.isEmpty() && page.cards.isNotEmpty()) throw IOException("Time range ignored")
    val next=if (high<end) (high+1).toString() else ""
    return Page(next,result.values.sortedWith(compareBy<Card>{it.created}.thenBy{it.meta.sortId}.thenBy{it.id}))
}

internal fun blogTagPath(blog: String) = "v1/blog/${segment(blog)}/post/tag/"

internal fun voteForm(answers: Set<Long>) = form(mapOf("answer" to answers.joinToString(",")))

internal fun commentPath(blog: String, post: String, offset: Long?, parent: Long?) = buildString {
    append("v1/blog/${segment(blog)}/post/${segment(post)}/comment/?limit=20&reply_limit=2&order=top")
    if (offset != null) append("&offset=$offset")
    if (parent != null) append("&parent_id=$parent")
}

internal class Library(private val service:Service) {
    private fun get(path:String) = service.call(path)
    fun page(blog: String?, filter:Filter, next: String):Page {
        val searching = filter.search.isNotBlank()
        fun read(query:Filter, cursor:String, limit:Int):Page {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val params = query.parameters(blog!=null,cursor,limit)
            return when {
                blog!=null && searching -> Bridge.search(get("v1/search/blog/post/?blog_url=${escape(blog)}&$params"))
                searching -> Bridge.search(get("v1/search/feed/post/?$params"))
                blog!=null -> Bridge.posts(get("v1/blog/${segment(blog)}/post/?$params"))
                else -> Bridge.feed(get("v1/feed/post/?$params"))
            }
        }
        if (blog==null && filter.oldest && !searching)
            return chronological(filter,next,System.currentTimeMillis()/1000,::read)
        return read(filter,next,if(blog==null) 10 else 20)
    }
    fun tags(blog:String?, cursor:String):Tags {
        if (blog!=null) return Bridge.tags(get(blogTagPath(blog)),true)
        val more = if(cursor.isEmpty()) "" else "&offset=${escape(cursor)}"
        return Bridge.tags(get("v1/search/feed/tag/?limit=40$more"),false)
    }
    fun blog(slug:String) = Bridge.blog(get("v1/blog/${segment(slug)}"))
    fun notices() = Bridge.notices(get("v1/notification/standalone/event/"))
    fun comments(card:Card, offset: Long? = null, parent: Long? = null):Comments {
        return Bridge.comments(get(commentPath(card.blog, card.id, offset, parent)))
    }
    fun vote(card: Card, poll: Poll, answers:Set<Long>?): Poll {
        if (poll.finished || card.access!=Access.OPEN) throw NoAccess()
        val id=segment(poll.id)
        if (answers==null) service.call("v1/poll/$id/vote","DELETE")
        else {
            if (answers.isEmpty() || (!poll.multiple && answers.size!=1) ||
                !poll.options.map{it.id}.containsAll(answers)) throw IllegalArgumentException()
            service.call("v1/poll/$id/vote","POST",voteForm(answers))
        }
        return Bridge.vote(get("v1/blog/${segment(card.blog)}/poll/$id"))
    }
    fun like(card:Card) {
        check(card.kind==Kind.LIVE)
        service.call("v1/blog/${segment(card.blog)}/video_stream/like",if(card.meta.liked) "DELETE" else "POST")
    }
}
