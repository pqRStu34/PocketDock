package dev.pocketdock.engine

import dev.pocketdock.data.model.PortForwardRule
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ForwardDiff(
    val toRemove: List<PortForwardRule>,
    val toAdd: List<PortForwardRule>
)

/**
 * Computes and applies incremental SLIRP port-forward diffs via QMP without restarting the VM.
 */
class PortForwardManager(private val qmpClient: QmpClient) {
    private val mutex = Mutex()
    private val activeRules = mutableMapOf<String, PortForwardRule>()

    fun clearActive() {
        activeRules.clear()
    }

    suspend fun reconcile(desiredRules: List<PortForwardRule>): List<String> = mutex.withLock {
        val errors = mutableListOf<String>()
        val diff = computeDiff(activeRules.values.toList(), desiredRules)

        for (rule in diff.toRemove) {
            val res = qmpClient.removeHostForward(rule.bindAddress, rule.hostPort, rule.protocol)
            if (res.isSuccess) {
                activeRules.remove(rule.key())
            } else {
                errors += "Remove ${rule.hostPort}: ${res.exceptionOrNull()?.message}"
            }
        }
        for (rule in diff.toAdd) {
            val res = qmpClient.addHostForward(
                bindAddress = rule.bindAddress,
                hostPort = rule.hostPort,
                guestPort = rule.guestPort,
                protocol = rule.protocol
            )
            if (res.isSuccess) {
                activeRules[rule.key()] = rule
            } else {
                errors += "Forward ${rule.bindAddress}:${rule.hostPort}->${rule.guestPort}: ${res.exceptionOrNull()?.message}"
            }
        }
        errors
    }

    companion object {
        fun PortForwardRule.key(): String = "$protocol:$hostPort:$guestPort:$bindScope"

        fun sanitize(rules: List<PortForwardRule>): List<PortForwardRule> {
            return rules.filter {
                it.enabled &&
                    it.hostPort in 1024..65535 &&
                    it.guestPort in 1..65535 &&
                    it.hostPort != QmpClient.CONTROL_PORT
            }.distinctBy { "${it.protocol}:${it.hostPort}" }
        }

        fun computeDiff(
            current: List<PortForwardRule>,
            desired: List<PortForwardRule>
        ): ForwardDiff {
            val currentMap = sanitize(current).associateBy { it.key() }
            val desiredMap = sanitize(desired).associateBy { it.key() }
            val toRemove = currentMap.filterKeys { it !in desiredMap }.values.toList()
            val toAdd = desiredMap.filterKeys { it !in currentMap }.values.toList()
            return ForwardDiff(toRemove = toRemove, toAdd = toAdd)
        }
    }
}
