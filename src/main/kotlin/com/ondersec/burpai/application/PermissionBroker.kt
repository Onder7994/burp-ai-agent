package com.ondersec.burpai.application

import com.ondersec.burpai.domain.DecisionKind
import com.ondersec.burpai.domain.DecisionSource
import com.ondersec.burpai.domain.MatcherKind
import com.ondersec.burpai.domain.PermissionDecision
import com.ondersec.burpai.domain.PermissionRequest
import com.ondersec.burpai.domain.PermissionRule
import com.ondersec.burpai.domain.RuleScope
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Takes user decisions and binds them to one concrete request. It never executes anything itself:
 * the decision is handed to [send], which answers the adapter for that requestId only.
 */
class PermissionBroker(
    private val persistentRules: RuleStore,
    private val send: suspend (PermissionRequest, PermissionDecision) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    interface RuleStore {
        fun loadRules(): List<PermissionRule>
        fun saveRule(rule: PermissionRule)
        fun deleteRule(id: String)
    }

    interface Listener {
        fun pendingChanged(pending: List<PermissionRequest>)
        fun decided(request: PermissionRequest, decision: PermissionDecision)
        fun rulesChanged()
    }

    private val pending = ConcurrentHashMap<String, PermissionRequest>()
    private val decided = ConcurrentHashMap.newKeySet<String>()
    private val sessionRules = ConcurrentHashMap<String, PermissionRule>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) { listeners += l }

    fun pending(): List<PermissionRequest> = pending.values.sortedBy { it.receivedAt }

    fun rules(): List<PermissionRule> {
        val now = clock()
        sessionRules.values.removeIf { it.expiresAt != null && it.expiresAt <= now }
        return sessionRules.values.sortedBy { it.createdAt } + persistentRules.loadRules().filter { it.expiresAt == null || it.expiresAt > now }
    }

    /**
     * New request from the provider. A matching deny rule wins over allow rules; otherwise the
     * request waits for the user. Returns the automatic decision, if any.
     */
    suspend fun onRequest(req: PermissionRequest): PermissionDecision? {
        if (req.requestId in decided || pending.containsKey(req.requestId)) return null // duplicate frame
        val now = clock()
        val matching = rules().filter { RuleMatcher.matches(it, req, now) }
        val rule = matching.firstOrNull { it.decision == DecisionKind.DENY } ?: matching.firstOrNull()
        if (rule != null) {
            val source = if (rule.scope == RuleScope.SESSION) DecisionSource.SESSION_RULE else DecisionSource.PERSISTENT_RULE
            val d = PermissionDecision(rule.decision, source, rule.id, "Matched rule: ${rule.describe()}")
            complete(req, d)
            return d
        }
        pending[req.requestId] = req
        fire { it.pendingChanged(pending()) }
        return null
    }

    /** A user decision. Ignored for unknown, already decided or expired requests. */
    suspend fun decide(requestId: String, kind: DecisionKind, newRule: RuleDraft? = null): Boolean {
        val req = pending.remove(requestId) ?: return false
        var ruleId: String? = null
        if (newRule != null) {
            val rule = PermissionRule(
                id = UUID.randomUUID().toString(), scope = newRule.scope, toolName = req.toolName, matcher = newRule.matcher,
                value = newRule.value, decision = kind, chatId = if (newRule.scope == RuleScope.SESSION) req.chatId else null,
                createdAt = clock(), expiresAt = newRule.ttlMillis?.let { clock() + it },
            )
            addRule(rule)
            ruleId = rule.id
        }
        val source = when {
            kind == DecisionKind.DENY -> DecisionSource.USER_DENY
            else -> DecisionSource.USER_ONCE
        }
        complete(req, PermissionDecision(kind, source, ruleId))
        fire { it.pendingChanged(pending()) }
        // Other requests already waiting that the new rule now covers.
        if (ruleId != null) {
            val now = clock()
            val rule = rules().first { it.id == ruleId }
            pending().filter { RuleMatcher.matches(rule, it, now) }.forEach { other ->
                pending.remove(other.requestId)
                complete(other, PermissionDecision(kind, if (rule.scope == RuleScope.SESSION) DecisionSource.SESSION_RULE else DecisionSource.PERSISTENT_RULE, rule.id))
            }
            fire { it.pendingChanged(pending()) }
        }
        return true
    }

    /** Adapter reported a resolution it made itself (timeout, cancel, transport loss). */
    fun onResolvedRemotely(requestId: String, allowed: Boolean, reason: String) {
        val req = pending.remove(requestId) ?: return
        decided += requestId
        val source = when (reason) {
            "timeout" -> DecisionSource.TIMEOUT
            "cancelled" -> DecisionSource.CANCELLED
            else -> DecisionSource.TRANSPORT_LOST
        }
        val d = PermissionDecision(if (allowed) DecisionKind.ALLOW else DecisionKind.DENY, source, message = reason)
        fire { it.decided(req, d); it.pendingChanged(pending()) }
    }

    /** Run ended or was cancelled: every waiting card is void; the adapter denies them itself. */
    fun dropRun(runId: String, source: DecisionSource) {
        val dropped = pending.values.filter { it.runId == runId }
        dropped.forEach { pending.remove(it.requestId); decided += it.requestId }
        dropped.forEach { req -> fire { it.decided(req, PermissionDecision(DecisionKind.DENY, source)) } }
        if (dropped.isNotEmpty()) fire { it.pendingChanged(pending()) }
    }

    fun addRule(rule: PermissionRule) {
        if (rule.scope == RuleScope.PERSISTENT) {
            require(rule.matcher != MatcherKind.ANY_INPUT || rule.decision == DecisionKind.DENY) {
                "Persistent allow rules must be narrow (no ANY_INPUT)"
            }
            persistentRules.saveRule(rule)
        } else sessionRules[rule.id] = rule
        fire { it.rulesChanged() }
    }

    /** Revocation applies immediately to every future request. */
    fun revokeRule(id: String) {
        if (sessionRules.remove(id) == null) persistentRules.deleteRule(id)
        fire { it.rulesChanged() }
    }

    fun clearSessionRules() {
        sessionRules.clear()
        fire { it.rulesChanged() }
    }

    private suspend fun complete(req: PermissionRequest, d: PermissionDecision) {
        decided += req.requestId
        try {
            send(req, d)
        } finally {
            fire { it.decided(req, d) }
        }
    }

    private fun fire(f: (Listener) -> Unit) = listeners.forEach { runCatching { f(it) } }

    data class RuleDraft(val scope: RuleScope, val matcher: MatcherKind, val value: String?, val ttlMillis: Long?)
}
