package info.loveyu.mfca.link.tcp

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Split 协议: 以指定分隔符切割消息。
 *
 * DSN 参数:
 *   split   - 分隔符字符串，支持 \n \r \t \0 \\ 转义
 *   maxLength - 单条消息最大长度，超长则判定无效
 */
class SplitProtocol(
    private val delimiter: ByteArray
) : TcpFrameProtocol {

    init {
        require(delimiter.isNotEmpty()) { "Split delimiter must not be empty" }
    }

    override val name: String = "split"

    private val failureTable: IntArray = buildFailureTable(delimiter)

    override fun frame(data: ByteArray): ByteArray = data + delimiter

    override suspend fun readLoop(
        input: InputStream,
        maxLength: Int,
        onMessage: (ByteArray) -> Unit,
        onInvalid: (String) -> Unit
    ) {
        val delimLen = delimiter.size
        var buffer = ByteArrayOutputStream()
        val readBuf = ByteArray(4096)
        var matchPos = 0

        while (currentCoroutineContext().isActive) {
            val bytesRead = input.read(readBuf)
            if (bytesRead == -1) return // stream closed

            for (i in 0 until bytesRead) {
                val b = readBuf[i]
                while (matchPos > 0 && b != delimiter[matchPos]) {
                    val nextMatch = failureTable[matchPos - 1]
                    val flushedCount = matchPos - nextMatch
                    buffer.write(delimiter, 0, flushedCount)
                    matchPos = nextMatch
                }
                if (b == delimiter[matchPos]) {
                    matchPos++
                    if (matchPos == delimLen) {
                        val data = buffer.toByteArray()
                        if (data.isNotEmpty()) {
                            onMessage(data)
                        }
                        if (buffer.size() > 64 * 1024) {
                            // 释放曾扩容到 MB 级的底层数组，避免长连接永久钉住大缓冲
                            buffer = ByteArrayOutputStream()
                        } else {
                            buffer.reset()
                        }
                        matchPos = 0
                    }
                } else {
                    buffer.write(b.toInt())
                }

                if (buffer.size() > maxLength) {
                    onInvalid("Split frame exceeds maxLength=$maxLength")
                    return
                }
            }
        }
    }

    companion object {
        private fun buildFailureTable(pattern: ByteArray): IntArray {
            val table = IntArray(pattern.size)
            var j = 0
            for (i in 1 until pattern.size) {
                while (j > 0 && pattern[i] != pattern[j]) {
                    j = table[j - 1]
                }
                if (pattern[i] == pattern[j]) {
                    j++
                }
                table[i] = j
            }
            return table
        }
    }
}
