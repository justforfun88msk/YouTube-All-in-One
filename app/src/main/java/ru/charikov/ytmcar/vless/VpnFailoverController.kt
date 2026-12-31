package ru.charikov.ytmcar.vless

sealed class FailoverDecision {
    data class RetrySame(val attempt: Int) : FailoverDecision()
    data class SwitchVlessServer(val nextIndex: Int) : FailoverDecision()
    data class SwitchTo(val backup: VpnProtocol) : FailoverDecision()
    data class Cooldown(val untilMs: Long) : FailoverDecision()
}

/**
 * Pure-Kotlin state machine for automatic VPN failover:
 * - Multi-server VLESS subscription: after 2 consecutive failures on the active VLESS server,
 *   rotates round-robin to the next VLESS server in the subscription.
 * - Dual-protocol (VLESS <-> AmneziaWG): switches to the backup protocol ONLY when both are configured.
 * - VLESS-only (no AWG configured): NEVER attempts protocol switch to AmneziaWG.
 * - Anti-loop cooldown when all available servers/protocols fail in one cycle.
 */
class VpnFailoverController(
    private val failuresBeforeSwitch: Int = FAILURES_BEFORE_FAILOVER,
    private val cooldownMs: Long = BOTH_FAILED_COOLDOWN_MS
) {
    var consecutiveFailures: Int = 0
        private set

    var cooldownUntilMs: Long = 0L
        private set

    private val failedInCycle = HashSet<VpnProtocol>()
    private val failedVlessIndicesInCycle = HashSet<Int>()

    fun isInCooldown(nowMs: Long): Boolean = nowMs < cooldownUntilMs

    fun recordSuccess() {
        consecutiveFailures = 0
        failedInCycle.clear()
        failedVlessIndicesInCycle.clear()
        cooldownUntilMs = 0L
    }

    fun recordFailure(
        activeProtocol: VpnProtocol,
        hasVlessConfig: Boolean,
        hasAwgConfig: Boolean,
        failoverEnabled: Boolean,
        nowMs: Long,
        vlessServerCount: Int = if (hasVlessConfig) 1 else 0,
        currentVlessIndex: Int = 0
    ): FailoverDecision {
        if (nowMs < cooldownUntilMs) {
            return FailoverDecision.Cooldown(cooldownUntilMs)
        }
        consecutiveFailures += 1
        if (consecutiveFailures < failuresBeforeSwitch) {
            return FailoverDecision.RetrySame(consecutiveFailures)
        }

        if (!failoverEnabled) {
            return FailoverDecision.RetrySame(consecutiveFailures)
        }

        // 1. Multi-server VLESS subscription round-robin rotation before protocol switch or cooldown.
        if (activeProtocol == VpnProtocol.VLESS && hasVlessConfig && vlessServerCount > 1) {
            val cur = currentVlessIndex.coerceIn(0, vlessServerCount - 1)
            failedVlessIndicesInCycle.add(cur)
            var nextIdx: Int? = null
            for (step in 1 until vlessServerCount) {
                val cand = (cur + step) % vlessServerCount
                if (cand !in failedVlessIndicesInCycle) {
                    nextIdx = cand
                    break
                }
            }
            if (nextIdx != null) {
                consecutiveFailures = 0
                return FailoverDecision.SwitchVlessServer(nextIdx)
            }
            // All VLESS servers failed in this cycle.
            failedVlessIndicesInCycle.clear()
            if (!hasAwgConfig) {
                consecutiveFailures = 0
                failedInCycle.clear()
                cooldownUntilMs = nowMs + cooldownMs
                return FailoverDecision.Cooldown(cooldownUntilMs)
            }
            // Fall through to AWG backup if AWG is configured and hasn't failed in this cycle.
        }

        // 2. Protocol failover (VLESS <-> AWG) ONLY when both protocols are configured.
        val bothConfigured = hasVlessConfig && hasAwgConfig
        if (!bothConfigured) {
            return FailoverDecision.RetrySame(consecutiveFailures)
        }

        failedInCycle.add(activeProtocol)
        val backup = if (activeProtocol == VpnProtocol.AWG) VpnProtocol.VLESS else VpnProtocol.AWG
        if (backup in failedInCycle) {
            consecutiveFailures = 0
            failedInCycle.clear()
            failedVlessIndicesInCycle.clear()
            cooldownUntilMs = nowMs + cooldownMs
            return FailoverDecision.Cooldown(cooldownUntilMs)
        }

        consecutiveFailures = 0
        return FailoverDecision.SwitchTo(backup)
    }

    /**
     * Triggered when the local VPN proxy opened, but the real YouTube reachability probe failed.
     * Immediately rotates to the next VLESS server (or backup protocol) instead of waiting for a second failure.
     */
    fun recordReachabilityFailure(
        activeProtocol: VpnProtocol,
        hasVlessConfig: Boolean,
        hasAwgConfig: Boolean,
        failoverEnabled: Boolean,
        nowMs: Long,
        vlessServerCount: Int = if (hasVlessConfig) 1 else 0,
        currentVlessIndex: Int = 0
    ): FailoverDecision {
        if (nowMs < cooldownUntilMs) {
            return FailoverDecision.Cooldown(cooldownUntilMs)
        }
        if (consecutiveFailures < failuresBeforeSwitch - 1) {
            consecutiveFailures = failuresBeforeSwitch - 1
        }
        return recordFailure(
            activeProtocol = activeProtocol,
            hasVlessConfig = hasVlessConfig,
            hasAwgConfig = hasAwgConfig,
            failoverEnabled = failoverEnabled,
            nowMs = nowMs,
            vlessServerCount = vlessServerCount,
            currentVlessIndex = currentVlessIndex
        )
    }

    companion object {
        const val FAILURES_BEFORE_FAILOVER = 2
        const val BOTH_FAILED_COOLDOWN_MS = 30_000L
    }
}
