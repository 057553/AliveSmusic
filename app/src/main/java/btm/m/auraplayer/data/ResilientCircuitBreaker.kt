package btm.m.auraplayer.data

/**
 * 轻量级按 key 熔断器：连续失败达到阈值后打开一段时间，到期自动半开放行一次探测。
 * 纯 Kotlin + 注入时钟，便于单测；不依赖 Android 类。
 */
internal class ResilientCircuitBreaker(
    private val failureThreshold: Int = 3,
    private val openMs: Long = 30_000L,
    private val maxOpenMs: Long = 5L * 60_000L,
    private val clock: () -> Long,
) {
    private data class State(
        var consecutiveFailures: Int = 0,
        var openUntilMs: Long = 0L,
        var openCount: Int = 0,
    )

    private val states = HashMap<String, State>()

    @Synchronized
    fun allow(key: String = DEFAULT_KEY): Boolean {
        val state = states[key] ?: return true
        return clock() >= state.openUntilMs
    }

    @Synchronized
    fun remainingBlockedMs(key: String = DEFAULT_KEY): Long {
        val state = states[key] ?: return 0L
        return (state.openUntilMs - clock()).coerceAtLeast(0L)
    }

    @Synchronized
    fun recordSuccess(key: String = DEFAULT_KEY) {
        states.remove(key)
    }

    @Synchronized
    fun recordFailure(key: String = DEFAULT_KEY) {
        val state = states.getOrPut(key) { State() }
        state.consecutiveFailures++
        if (state.consecutiveFailures >= failureThreshold) {
            state.openCount++
            val multiplier = 1L shl (state.openCount - 1).coerceIn(0, 4)
            val duration = (openMs * multiplier).coerceAtMost(maxOpenMs)
            state.openUntilMs = clock() + duration
            state.consecutiveFailures = 0
        }
    }

    @Synchronized
    fun reset(key: String? = null) {
        if (key == null) states.clear() else states.remove(key)
    }

    companion object {
        const val DEFAULT_KEY = "default"
    }
}
