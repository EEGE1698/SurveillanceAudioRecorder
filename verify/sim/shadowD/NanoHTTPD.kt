package fi.iki.elonen

import java.io.InputStream

/**
 * 測試用的 NanoHTTPD：不開任何 socket，只把 serve() 回傳的狀態碼、類型與標頭記下來。
 *
 * 簽章與 verify/tools/stubs/nanohttpd.kt（編譯樁）逐項相同——AudioStreamingServer 是對著那份樁編譯的，
 * 測試時把這份放在 classpath 前面，位元碼不用重編就能直接用。
 *
 * 這份驗證的是「我們自己的 serve() 邏輯」：位址檢查在 token 檢查之前、讀哪個標頭、回什麼狀態碼與標頭。
 * 真正的 NanoHTTPD 行為（請求標頭解析、以真實連線位址覆寫 remote-addr）不在這裡，這個環境驗證不了，
 * 只能靠讀 2.3.1 的原始碼確認（見 BUILD_README 的限制說明）。
 */
open class NanoHTTPD(port: Int) {
    val listeningPort: Int = port
    val SOCKET_READ_TIMEOUT: Int = 5000
    open fun start(timeout: Int, daemon: Boolean) {}
    open fun stop() {}
    open fun serve(session: IHTTPSession): Response = Response()

    fun newFixedLengthResponse(status: Response.Status, mimeType: String, txt: String?): Response =
        Response().also { it.status = status; it.mime = mimeType; it.text = txt }

    fun newFixedLengthResponse(msg: String?): Response =
        Response().also { it.status = Response.Status.OK; it.text = msg }

    fun newChunkedResponse(status: Response.Status, mimeType: String, data: InputStream): Response =
        Response().also { it.status = status; it.mime = mimeType; it.chunked = true }

    interface IHTTPSession {
        val uri: String
        val parameters: Map<String, List<String>>
        val headers: Map<String, String>
    }

    open class Response {
        var status: Status? = null
        var mime: String? = null
        var text: String? = null
        var chunked: Boolean = false
        val headers = LinkedHashMap<String, String>()
        fun addHeader(name: String, value: String) { headers[name] = value }
        enum class Status {
            OK, NOT_FOUND, UNAUTHORIZED, FORBIDDEN, SERVICE_UNAVAILABLE, INTERNAL_ERROR, BAD_REQUEST
        }
    }

    companion object { const val SOCKET_READ_TIMEOUT_C: Int = 5000 }
}
