package btm.m.auraplayer.playback

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 云端播放地址解析（网易云 / QQ / 酷狗）的硬超时闸门。
 *
 * 取源调用跑在 ExoPlayer 的 loader 线程里，底层是阻塞网络请求：一旦上游接口或进程内的酷狗取源服务
 * 卡住（既不返回也不断开），loader 会无限期停在 DataSource.open() 里。播放器表现就是停在 0:00 缓冲：
 * 不出声、进度不动、不报播放错误、也不会触发智能换源。
 *
 * 这里把取源放到独立线程并加墙钟超时，超时即抛 IOException，让播放器按正常的
 * 「报错 → 重试 → 降档 → 智能换源」链路处理，不再无声卡死。
 */
internal object CloudResolve {
    private val counter = AtomicInteger(0)
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "aura-cloud-resolve-${counter.incrementAndGet()}").apply {
            isDaemon = true
        }
    }

    fun <T> await(timeoutMs: Long, label: String = "resolve", block: () -> T): T {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val future = pool.submit(Callable { block() })
        return try {
            val result = future.get(timeoutMs, TimeUnit.MILLISECONDS)
            PlaybackDiag.log("RESOLVE", "$label ok ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
            result
        } catch (e: TimeoutException) {
            future.cancel(true)
            PlaybackDiag.log("RESOLVE", "$label TIMEOUT after ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
            throw IOException("RESOLVE_TIMEOUT")
        } catch (e: ExecutionException) {
            val cause = e.cause
            PlaybackDiag.log("RESOLVE", "$label failed ${android.os.SystemClock.elapsedRealtime() - startedAt}ms: ${cause?.javaClass?.simpleName}: ${cause?.message}")
            when (cause) {
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException("RESOLVE_FAILED", cause)
            }
        } catch (e: InterruptedException) {
            future.cancel(true)
            PlaybackDiag.log("RESOLVE", "$label interrupted")
            Thread.currentThread().interrupt()
            throw IOException("RESOLVE_INTERRUPTED")
        }
    }
}