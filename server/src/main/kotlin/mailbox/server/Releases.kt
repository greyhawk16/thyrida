package mailbox.server

import mailbox.protocol.Version
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.concurrent.thread

/**
 * 가장 새 앱 버전을 하루에 한 번 GitHub의 릴리스 목록에서 읽어 메모리에 둔다. 앱은 이 번호만 서버에서 받는다.
 * 앱이 GitHub에 직접 물으면 폰의 IP와 이 앱을 쓴다는 사실이 GitHub에 드러난다. 서버가 물으면 서버의 IP만 드러난다.
 * 실패하면 전에 읽은 번호를 그대로 둔다. 디스크에는 아무것도 적지 않는다.
 */
class Releases(private val fetch: () -> String = ::download) {
    @Volatile
    var newest = ""
        private set

    fun refresh() {
        val found = runCatching { Version.newest(TAG.findAll(fetch()).map { it.groupValues[1] }.toList()) }.getOrDefault("")
        if (found.isNotEmpty()) newest = found
    }

    /** 켤 때 한 번, 그 뒤로 하루에 한 번 읽는다. */
    fun start() {
        thread(isDaemon = true, name = "releases") {
            while (true) {
                refresh()
                Thread.sleep(Duration.ofDays(1).toMillis())
            }
        }
    }

    companion object {
        /** 앱을 올리는 곳. 릴리스가 모두 시험판으로 올라와 있어 `latest` 대신 목록을 읽는다. */
        const val URL = "https://api.github.com/repos/greyhawk16/thyrida/releases?per_page=30"
        private val TAG = Regex(""""tag_name"\s*:\s*"([^"]{1,24})"""")
        private const val MAX_BYTES = 2_000_000

        private fun download(): String {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
            val request = HttpRequest.newBuilder(URI(URL)).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json").header("User-Agent", "thyrida-server").build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            return response.body().use { body ->
                check(response.statusCode() == 200) { "status ${response.statusCode()}" }
                body.readNBytes(MAX_BYTES).decodeToString()
            }
        }
    }
}
