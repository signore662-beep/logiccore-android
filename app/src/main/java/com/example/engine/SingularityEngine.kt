package com.example.engine

import java.io.File
import kotlin.math.abs

/**
 * Pure Kotlin port of SingularityEngine (CDCL SAT Solver) from singularity_core.cpp.
 * Features:
 * - 2-Watched-Literals unit propagation
 * - 1-UIP conflict analysis with VSIDS activity bumping & rescaling
 * - Literal Block Distance (LBD) computation & clause database reduction
 * - Phase saving & Luby restart schedule
 * - DRAT proof tracing (in-memory + optional file output)
 * - Clause normalization (deduplication & tautology removal)
 * - Assumptions solving & DIMACS CNF loader
 */
class ProofTracer(private val outputFile: File? = null) {
    private val builder = StringBuilder()
    private var lineCount = 0

    fun logClause(lits: IntArray, deleted: Boolean = false) {
        if (lineCount < MAX_MEMORY_LINES) {
            if (deleted) builder.append("d ")
            for (l in lits) {
                builder.append(l).append(' ')
            }
            builder.append("0\n")
            lineCount++
        }
    }

    fun buildText(): String {
        val text = builder.toString()
        outputFile?.let { file ->
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(text)
            }
        }
        return text
    }

    companion object {
        private const val MAX_MEMORY_LINES = 5000
    }
}

data class SatStats(
    val conflicts: Long = 0,
    val restarts: Long = 0,
    val propagations: Long = 0,
    val activeLearnts: Int = 0,
)

data class SatResult(
    val status: SatStatus,
    val model: IntArray = intArrayOf(),
    val stats: SatStats = SatStats(),
    val dratProof: String = "",
    val nVars: Int = 0,
    val clauses: List<List<Int>> = emptyList(),
    val clauseLabels: List<String> = emptyList(),
    val assumptions: IntArray = intArrayOf(),
    val assignment: Map<String, Boolean> = emptyMap(),
    val message: String? = null,
    val elapsedMs: Long = 0L,
    val modelVerified: Boolean = false,
    val proofVerification: ProofVerificationResult? = null,
    val unsatCoreLabels: List<String> = emptyList(),
    val alternateModels: List<Map<String, Boolean>> = emptyList(),
)

enum class SatStatus {
    SAT,
    UNSAT,
    UNKNOWN,
    ERROR,
}

class SingularityEngine(
    private val nVars: Int,
    proofFile: File? = null,
    private val maxConflicts: Long = 250_000L,
) {
    private class Clause(
        val lits: IntArray,
        var lbd: Int,
        val redundant: Boolean,
        var locked: Boolean = false,
        var deleted: Boolean = false,
    )

    private val assign = ByteArray(nVars + 1) // 1: True, -1: False, 0: Unassigned
    private val level = IntArray(nVars + 1) { -1 }
    private val reason = arrayOfNulls<Clause>(nVars + 1)
    private val trail = ArrayList<Int>(nVars + 1)
    private val vsids = DoubleArray(nVars + 1)
    private val phase = ByteArray(nVars + 1) { 1 }
    private val watchers = Array(2 * nVars + 1) { ArrayList<Clause>() }
    private val allClauses = ArrayList<Clause>()
    private val learnts = ArrayList<Clause>()
    private val lbdMark = IntArray(nVars + 2)
    private val recordedClauses = ArrayList<List<Int>>()

    private var lbdStamp = 0
    private var qhead = 0
    private var decLevel = 0
    private var assumptionLevel = 0
    private var conflicts = 0L
    private var restarts = 0L
    private var propagations = 0L
    private var varInc = 1.0
    private val varDecay = 0.95
    private val tracer = ProofTracer(proofFile)

    private fun litIdx(lit: Int): Int = lit + nVars

    private fun litVal(lit: Int): Byte {
        val v = abs(lit)
        val a = assign[v]
        return when {
            a == 0.toByte() -> 0
            lit > 0 -> a
            else -> (-a).toByte()
        }
    }

    private fun bumpVar(v: Int) {
        vsids[v] += varInc
        if (vsids[v] > 1e100) {
            for (i in 1..nVars) {
                vsids[i] *= 1e-100
            }
            varInc *= 1e-100
        }
    }

    private fun computeLbd(lits: IntArray): Int {
        lbdStamp++
        var count = 0
        for (l in lits) {
            val lv = level[abs(l)]
            if (lv > 0 && lbdMark[lv] != lbdStamp) {
                lbdMark[lv] = lbdStamp
                count++
            }
        }
        return count
    }

    private fun enqueue(lit: Int, reasonClause: Clause?) {
        val v = abs(lit)
        val a: Byte = if (lit > 0) 1 else -1
        assign[v] = a
        phase[v] = a
        level[v] = decLevel
        reason[v] = reasonClause
        trail.add(v)
    }

    private fun propagate(): Clause? {
        while (qhead < trail.size) {
            val p = trail[qhead++]
            propagations++
            val falseLit = if (assign[p] == 1.toByte()) -p else p
            val ws = watchers[litIdx(falseLit)]
            var i = 0
            while (i < ws.size) {
                val c = ws[i]
                if (c.deleted) {
                    val last = ws.removeAt(ws.lastIndex)
                    if (i < ws.size) ws[i] = last
                    continue
                }
                if (c.lits.size == 1) {
                    val v0 = litVal(c.lits[0])
                    if (v0 == (-1).toByte()) return c
                    if (v0 == 0.toByte()) enqueue(c.lits[0], c)
                    i++
                    continue
                }
                if (c.lits[0] == falseLit) {
                    val tmp = c.lits[0]
                    c.lits[0] = c.lits[1]
                    c.lits[1] = tmp
                }
                if (litVal(c.lits[0]) == 1.toByte()) {
                    i++
                    continue
                }
                var found = false
                for (j in 2 until c.lits.size) {
                    if (litVal(c.lits[j]) != (-1).toByte()) {
                        val tmp = c.lits[1]
                        c.lits[1] = c.lits[j]
                        c.lits[j] = tmp
                        watchers[litIdx(c.lits[1])].add(c)
                        val last = ws.removeAt(ws.lastIndex)
                        if (i < ws.size) ws[i] = last
                        found = true
                        break
                    }
                }
                if (!found) {
                    if (litVal(c.lits[0]) == (-1).toByte()) return c
                    enqueue(c.lits[0], c)
                    i++
                }
            }
        }
        return null
    }

    private fun backjump(target: Int) {
        val didPop = trail.isNotEmpty() && level[trail.last()] > target
        while (trail.isNotEmpty() && level[trail.last()] > target) {
            val v = trail.removeAt(trail.lastIndex)
            assign[v] = 0
            level[v] = -1
            reason[v] = null
        }
        qhead = if (didPop) trail.size else minOf(qhead, trail.size)
        decLevel = target
    }

    private fun analyzeConflict(initialConflict: Clause): Pair<IntArray, Int> {
        var confl: Clause? = initialConflict
        val outLearnt = ArrayList<Int>()
        outLearnt.add(0) // slot for asserting 1UIP literal
        val seen = BooleanArray(nVars + 1)
        var pathC = 0
        var idx = trail.size - 1
        var p = 0

        while (true) {
            val start = if (p == 0) 0 else 1
            val current = confl ?: break
            for (j in start until current.lits.size) {
                val q = current.lits[j]
                val v = abs(q)
                if (!seen[v] && level[v] > 0) {
                    seen[v] = true
                    bumpVar(v)
                    if (level[v] >= decLevel) {
                        pathC++
                    } else {
                        outLearnt.add(q)
                    }
                }
            }
            while (idx >= 0 && !seen[trail[idx]]) {
                idx--
            }
            if (idx < 0) break
            p = trail[idx--]
            seen[p] = false
            pathC--
            if (pathC == 0) break
            confl = reason[p]
            if (confl == null) break
        }

        if (p == 0) {
            return Pair(intArrayOf(), 0)
        }
        outLearnt[0] = if (assign[p] == 1.toByte()) -p else p
        if (outLearnt.size == 1) {
            return Pair(outLearnt.toIntArray(), 0)
        }

        var btLevel = 0
        var maxI = 1
        for (i in 1 until outLearnt.size) {
            val lv = level[abs(outLearnt[i])]
            if (lv > btLevel) {
                btLevel = lv
                maxI = i
            }
        }
        val tmp = outLearnt[1]
        outLearnt[1] = outLearnt[maxI]
        outLearnt[maxI] = tmp
        return Pair(outLearnt.toIntArray(), btLevel)
    }

    private fun pickBranchingVar(): Int {
        var maxAct = -1.0
        var best = -1
        for (i in 1..nVars) {
            if (assign[i] == 0.toByte() && vsids[i] > maxAct) {
                maxAct = vsids[i]
                best = i
            }
        }
        return best
    }

    private fun reduceDb() {
        for (v in trail) {
            reason[v]?.locked = true
        }
        val kept = ArrayList<Clause>(learnts.size)
        for (c in learnts) {
            val isLocked = c.locked
            c.locked = false
            if (!isLocked && c.lbd > 4 && c.lits.size > 3) {
                c.deleted = true
                tracer.logClause(c.lits, deleted = true)
            } else {
                kept.add(c)
            }
        }
        learnts.clear()
        learnts.addAll(kept)
    }

    private fun cdclMain(activeAssumptions: IntArray): SatStatus {
        var restartLimit = luby(restarts) * 100L
        var nextReduce = 2000L

        while (true) {
            val conflict = propagate()
            if (conflict != null) {
                conflicts++
                if (conflicts >= maxConflicts) {
                    return SatStatus.UNKNOWN
                }
                if (decLevel <= assumptionLevel) {
                    tracer.logClause(intArrayOf())
                    return SatStatus.UNSAT
                }
                val (learnt, btLevel) = analyzeConflict(conflict)
                val lbd = computeLbd(learnt)
                varInc /= varDecay
                val safeBtLevel = maxOf(btLevel, 0)
                backjump(safeBtLevel)
                tracer.logClause(learnt)
                val c = Clause(learnt, lbd, redundant = true)
                if (learnt.size > 1) {
                    watchers[litIdx(learnt[0])].add(c)
                    watchers[litIdx(learnt[1])].add(c)
                }
                learnts.add(c)
                allClauses.add(c)
                enqueue(learnt[0], c)
                if (activeAssumptions.isNotEmpty() && safeBtLevel < assumptionLevel) {
                    if (propagate() != null) {
                        tracer.logClause(intArrayOf())
                        return SatStatus.UNSAT
                    }
                    for (lit in activeAssumptions) {
                        if (abs(lit) !in 1..nVars) continue
                        val v = litVal(lit)
                        if (v == (-1).toByte()) {
                            tracer.logClause(intArrayOf())
                            return SatStatus.UNSAT
                        }
                        if (v == 0.toByte()) {
                            decLevel++
                            enqueue(lit, null)
                            if (propagate() != null) {
                                tracer.logClause(intArrayOf())
                                return SatStatus.UNSAT
                            }
                        }
                    }
                    assumptionLevel = decLevel
                }
                if (conflicts >= nextReduce) {
                    reduceDb()
                    nextReduce = conflicts + 2000L
                }
                if (conflicts >= restartLimit) {
                    restarts++
                    restartLimit = conflicts + luby(restarts) * 100L
                    backjump(assumptionLevel)
                }
            } else {
                val next = pickBranchingVar()
                if (next == -1) return SatStatus.SAT
                decLevel++
                enqueue(next * phase[next].toInt(), null)
            }
        }
    }

    fun addClause(rawLits: List<Int>): Boolean {
        if (rawLits.isEmpty()) {
            tracer.logClause(intArrayOf())
            return false
        }
        val filtered = rawLits.filter { it != 0 && abs(it) <= nVars }
        if (filtered.isEmpty()) {
            tracer.logClause(intArrayOf())
            return false
        }
        recordedClauses.add(filtered)
        // Normalize: deduplicate and drop tautologies (x and -x)
        val sorted = filtered.distinct().sorted()
        val set = sorted.toHashSet()
        for (l in sorted) {
            if (set.contains(-l)) {
                return true // tautology is always satisfied
            }
        }
        val lits = sorted.toIntArray()
        val c = Clause(lits, lits.size, redundant = false)
        if (lits.size == 1) {
            val v0 = litVal(lits[0])
            if (v0 == (-1).toByte()) {
                tracer.logClause(intArrayOf())
                return false
            }
            if (v0 == 0.toByte()) enqueue(lits[0], c)
        } else {
            watchers[litIdx(lits[0])].add(c)
            watchers[litIdx(lits[1])].add(c)
        }
        allClauses.add(c)
        return true
    }

    fun solve(assumptions: IntArray = intArrayOf()): SatStatus {
        backjump(0)
        assumptionLevel = 0
        if (propagate() != null) {
            tracer.logClause(intArrayOf())
            return SatStatus.UNSAT
        }
        for (lit in assumptions) {
            if (abs(lit) !in 1..nVars) continue
            val v = litVal(lit)
            if (v == (-1).toByte()) {
                tracer.logClause(intArrayOf())
                return SatStatus.UNSAT
            }
            if (v == 0.toByte()) {
                decLevel++
                enqueue(lit, null)
                if (propagate() != null) {
                    backjump(0)
                    tracer.logClause(intArrayOf())
                    return SatStatus.UNSAT
                }
            }
        }
        assumptionLevel = decLevel
        return cdclMain(assumptions)
    }

    fun getModel(): IntArray {
        val model = IntArray(nVars)
        for (v in 1..nVars) {
            model[v - 1] = if (assign[v] >= 0) v else -v
        }
        return model
    }

    fun getStats(): SatStats = SatStats(
        conflicts = conflicts,
        restarts = restarts,
        propagations = propagations,
        activeLearnts = learnts.size,
    )

    fun getDratProof(): String = tracer.buildText()

    fun getRecordedClauses(): List<List<Int>> = recordedClauses.toList()

    companion object {
        fun luby(index: Long): Long {
            var i = index
            var size = 1L
            var seq = 0
            while (size < i + 1L) {
                seq++
                size = 2L * size + 1L
            }
            while (size - 1L != i) {
                size = (size - 1L) shr 1
                seq--
                i %= size
            }
            return 1L shl seq
        }

        fun parseDimacs(text: String): Pair<Int, List<List<Int>>> {
            var headerVars = 0
            var maxSeenVar = 0
            val clauses = ArrayList<List<Int>>()
            val current = ArrayList<Int>()

            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith('c')) continue
                if (line.startsWith('p')) {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3) {
                        headerVars = parts[2].toIntOrNull() ?: 0
                    }
                    continue
                }
                for (tok in line.split(Regex("\\s+"))) {
                    val lit = tok.toIntOrNull() ?: continue
                    if (lit == 0) {
                        if (current.isNotEmpty()) {
                            clauses.add(current.toList())
                            current.clear()
                        }
                    } else {
                        maxSeenVar = maxOf(maxSeenVar, abs(lit))
                        current.add(lit)
                    }
                }
            }
            if (current.isNotEmpty()) {
                clauses.add(current.toList())
            }
            return Pair(maxOf(headerVars, maxSeenVar), clauses)
        }

        fun verifyModel(clauses: List<List<Int>>, model: IntArray): Boolean {
            if (clauses.isEmpty()) return true
            val assign = HashMap<Int, Boolean>(model.size)
            for (lit in model) {
                assign[abs(lit)] = lit > 0
            }
            return clauses.all { clause ->
                clause.any { lit ->
                    val value = assign[abs(lit)] ?: false
                    if (lit > 0) value else !value
                }
            }
        }

        private fun isUnsat(
            nVars: Int,
            clauses: List<List<Int>>,
            assumptions: IntArray,
        ): Boolean {
            val solver = SingularityEngine(nVars = nVars, maxConflicts = 25_000L)
            for (cl in clauses) {
                if (!solver.addClause(cl)) return true
            }
            return solver.solve(assumptions) == SatStatus.UNSAT
        }

        /**
         * Deletion-based Minimal Unsatisfiable Subset (MUS) extractor.
         * Returns the exact minimal list of conflicting human-readable labels (or CNF clause strings).
         */
        fun findMinimalUnsatCore(
            nVars: Int,
            clauses: List<List<Int>>,
            labels: List<String>,
            assumptions: IntArray = intArrayOf(),
        ): List<String> {
            if (clauses.isEmpty() || !isUnsat(nVars, clauses, assumptions)) {
                return emptyList()
            }
            val activeIndices = clauses.indices.toMutableList()
            var pos = 0
            while (pos < activeIndices.size) {
                val removed = activeIndices.removeAt(pos)
                val candidate = activeIndices.map { clauses[it] }
                if (!isUnsat(nVars, candidate, assumptions)) {
                    // Clause is essential to keep UNSAT -> restore it
                    activeIndices.add(pos, removed)
                    pos++
                }
            }
            val result = LinkedHashSet<String>()
            for (idx in activeIndices) {
                val label = labels.getOrNull(idx)?.takeIf { it.isNotBlank() }
                    ?: clauses[idx].joinToString(" ") + " 0"
                result.add(label)
            }
            return result.toList()
        }

        /**
         * Bounded model enumeration using negated-model blocking clauses.
         * Returns up to `maxModels` distinct satisfying models (excluding the seed model if provided).
         */
        fun enumerateModels(
            nVars: Int,
            clauses: List<List<Int>>,
            assumptions: IntArray = intArrayOf(),
            seedModel: IntArray? = null,
            maxModels: Int = 16,
        ): List<IntArray> {
            if (nVars <= 0 || maxModels <= 0) return emptyList()
            val found = ArrayList<IntArray>()
            val workingClauses = ArrayList<List<Int>>(clauses.size + maxModels)
            workingClauses.addAll(clauses)
            if (seedModel != null && seedModel.isNotEmpty()) {
                workingClauses.add(seedModel.map { -it })
            }

            while (found.size < maxModels) {
                val solver = SingularityEngine(nVars = nVars, maxConflicts = 25_000L)
                var ok = true
                for (cl in workingClauses) {
                    if (!solver.addClause(cl)) {
                        ok = false
                        break
                    }
                }
                if (!ok || solver.solve(assumptions) != SatStatus.SAT) break
                val model = solver.getModel()
                if (!verifyModel(clauses, model)) break
                found.add(model)
                workingClauses.add(model.map { -it })
            }
            return found
        }
    }
}
