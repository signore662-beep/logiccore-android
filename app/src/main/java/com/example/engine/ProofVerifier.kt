package com.example.engine

import kotlin.math.abs

data class ProofVerificationResult(
    val isValid: Boolean,
    val verifiedSteps: Int = 0,
    val deletedClauses: Int = 0,
    val derivedEmptyClause: Boolean = false,
    val failedAtStep: Int? = null,
    val message: String,
)

/**
 * Independent RUP/DRAT proof verifier.
 * Verifies every added clause in a DRAT trace via Reverse Unit Propagation (RUP)
 * against the active clause database (original formula + assumptions + prior lemmas),
 * handles clause deletions ("d ... 0"), and confirms derivation of the empty clause "0" on UNSAT.
 */
object ProofVerifier {

    fun verifyDrat(
        nVars: Int,
        originalClauses: List<List<Int>>,
        assumptions: IntArray,
        dratProof: String,
    ): ProofVerificationResult {
        if (nVars <= 0) {
            return ProofVerificationResult(
                isValid = false,
                message = "Numero di variabili non valido.",
            )
        }

        val activeClauses = ArrayList<IntArray>(originalClauses.size + 64)
        for (cl in originalClauses) {
            val norm = normalizeClause(cl) ?: continue // skip tautology
            activeClauses.add(norm)
        }
        for (a in assumptions) {
            if (abs(a) in 1..nVars) {
                activeClauses.add(intArrayOf(a))
            }
        }

        // First check if original formula + assumptions already conflict by unit propagation alone
        val baseConflict = !hasNoRupConflict(nVars, activeClauses)
        var verifiedSteps = 0
        var deletedCount = 0
        var derivedEmpty = false

        val lines = dratProof.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (lines.isEmpty()) {
            return if (baseConflict) {
                ProofVerificationResult(
                    isValid = true,
                    verifiedSteps = 0,
                    derivedEmptyClause = true,
                    message = "Conflitto diretto verificato tramite propagazione unitaria.",
                )
            } else {
                ProofVerificationResult(
                    isValid = false,
                    message = "Traccia DRAT vuota.",
                )
            }
        }

        for ((idx, line) in lines.withIndex()) {
            val stepNum = idx + 1
            val isDeletion = line.startsWith("d ") || line == "d"
            val tokens = (if (isDeletion) line.substring(1) else line)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }

            val lits = ArrayList<Int>()
            for (tok in tokens) {
                val v = tok.toIntOrNull()
                    ?: return ProofVerificationResult(
                        isValid = false,
                        verifiedSteps = verifiedSteps,
                        deletedClauses = deletedCount,
                        failedAtStep = stepNum,
                        message = "Token non valido al passo $stepNum: '$tok'.",
                    )
                if (v == 0) break
                if (abs(v) > nVars) {
                    return ProofVerificationResult(
                        isValid = false,
                        verifiedSteps = verifiedSteps,
                        deletedClauses = deletedCount,
                        failedAtStep = stepNum,
                        message = "Letterale fuori intervallo al passo $stepNum: $v.",
                    )
                }
                lits.add(v)
            }

            if (isDeletion) {
                val normDel = normalizeClause(lits)
                if (normDel != null) {
                    val pos = activeClauses.indexOfFirst { it.contentEquals(normDel) }
                    if (pos >= 0) {
                        activeClauses.removeAt(pos)
                        deletedCount++
                    }
                }
                continue
            }

            if (lits.isEmpty()) {
                // Verify empty clause via unit propagation over activeClauses
                if (hasNoRupConflict(nVars, activeClauses)) {
                    return ProofVerificationResult(
                        isValid = false,
                        verifiedSteps = verifiedSteps,
                        deletedClauses = deletedCount,
                        failedAtStep = stepNum,
                        message = "Clausola vuota (0) non giustificata al passo $stepNum.",
                    )
                }
                derivedEmpty = true
                verifiedSteps++
                break
            }

            val norm = normalizeClause(lits)
            if (norm == null) {
                // Tautology is trivially implied
                verifiedSteps++
                continue
            }

            // RUP check: assume negation of every literal in `norm`, verify unit propagation hits conflict
            if (!isRupImplied(nVars, activeClauses, norm)) {
                return ProofVerificationResult(
                    isValid = false,
                    verifiedSteps = verifiedSteps,
                    deletedClauses = deletedCount,
                    failedAtStep = stepNum,
                    message = "Clausola appresa non verificata via RUP al passo $stepNum.",
                )
            }

            activeClauses.add(norm)
            verifiedSteps++
        }

        return if (derivedEmpty) {
            ProofVerificationResult(
                isValid = true,
                verifiedSteps = verifiedSteps,
                deletedClauses = deletedCount,
                derivedEmptyClause = true,
                message = "Prova DRAT verificata ($verifiedSteps passi RUP, $deletedCount eliminazioni).",
            )
        } else {
            ProofVerificationResult(
                isValid = false,
                verifiedSteps = verifiedSteps,
                deletedClauses = deletedCount,
                derivedEmptyClause = false,
                message = "Passi validi ($verifiedSteps), ma manca la clausola vuota finale (0).",
            )
        }
    }

    private fun normalizeClause(lits: List<Int>): IntArray? {
        if (lits.isEmpty()) return intArrayOf()
        val sorted = lits.distinct().sorted()
        val seen = HashSet<Int>(sorted.size * 2)
        for (l in sorted) {
            if (seen.contains(-l)) return null // tautology
            seen.add(l)
        }
        return sorted.toIntArray()
    }

    private fun isRupImplied(nVars: Int, clauses: List<IntArray>, candidate: IntArray): Boolean {
        val extra = ArrayList<IntArray>(candidate.size)
        for (l in candidate) {
            extra.add(intArrayOf(-l))
        }
        return !hasNoRupConflict(nVars, clauses, extra)
    }

    /**
     * Returns true if unit propagation finishes without conflict; false if a contradiction is found.
     */
    private fun hasNoRupConflict(
        nVars: Int,
        clauses: List<IntArray>,
        extraUnits: List<IntArray> = emptyList(),
    ): Boolean {
        val assign = ByteArray(nVars + 1) // 0=unassigned, 1=true, -1=false
        val queue = ArrayList<Int>(nVars)
        var qHead = 0

        fun enqueue(lit: Int): Boolean {
            val v = abs(lit)
            val needed: Byte = if (lit > 0) 1 else -1
            val current = assign[v]
            if (current == 0.toByte()) {
                assign[v] = needed
                queue.add(v)
                return true
            }
            return current == needed
        }

        // Seed all unit clauses
        for (cl in clauses) {
            if (cl.isEmpty()) return false
            if (cl.size == 1 && !enqueue(cl[0])) return false
        }
        for (cl in extraUnits) {
            if (cl.isEmpty()) return false
            if (cl.size == 1 && !enqueue(cl[0])) return false
        }

        // Iterative BCP (simple & completely independent from SingularityEngine's 2WL)
        var changed = true
        while (changed || qHead < queue.size) {
            changed = false
            qHead = queue.size
            for (cl in clauses) {
                var sat = false
                var unassignedCount = 0
                var lastUnassigned = 0
                for (lit in cl) {
                    val v = abs(lit)
                    val a = assign[v]
                    if (a == 0.toByte()) {
                        unassignedCount++
                        lastUnassigned = lit
                        if (unassignedCount > 1) break
                    } else if ((lit > 0 && a == 1.toByte()) || (lit < 0 && a == (-1).toByte())) {
                        sat = true
                        break
                    }
                }
                if (sat) continue
                if (unassignedCount == 0) return false
                if (unassignedCount == 1) {
                    if (!enqueue(lastUnassigned)) return false
                    changed = true
                }
            }
        }
        return true
    }
}
