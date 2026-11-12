package fi.iki.elonen
import java.io.InputStream
open class NanoHTTPD(port: Int) {
    val listeningPort: Int = port
    val SOCKET_READ_TIMEOUT: Int = 5000
    open fun start(timeout: Int, daemon: Boolean) {}
    open fun stop() {}
    open fun serve(session: IHTTPSession): Response = Response()
    fun newFixedLengthResponse(status: Response.Status, mimeType: String, txt: String?): Response = Response()
    fun newFixedLengthResponse(msg: String?): Response = Response()
    fun newChunkedResponse(status: Response.Status, mimeType: String, data: InputStream): Response = Response()
    interface IHTTPSession {
        val uri: String
        val parameters: Map<String, List<String>>
        val headers: Map<String, String>
    }
    open class Response {
        fun addHeader(name: String, value: String) {}
        enum class Status {
            OK, NOT_FOUND, UNAUTHORIZED, FORBIDDEN, SERVICE_UNAVAILABLE, INTERNAL_ERROR, BAD_REQUEST
        }
    }
    companion object { const val SOCKET_READ_TIMEOUT_C: Int = 5000 }
}
