package com.example

import com.example.engine.RuleCompiler
import com.example.engine.SatStatus
import com.example.engine.SingularityEngine
import com.example.engine.SketchEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class LogicCoreSimulationTest {

    private fun bruteForceSat(nVars: Int, clauses: List<List<Int>>, assumptions: IntArray = intArrayOf()): Boolean {
        val total = 1 shl nVars
        for (mask in 0 until total) {
            var assumptionsOk = true
            for (a in assumptions) {
                val v = abs(a) - 1
                val bit = (mask ushr v) and 1 == 1
                if ((a > 0 && !bit) || (a < 0 && bit)) {
                    assumptionsOk = false
                    break
                }
            }
            if (!assumptionsOk) continue

            var allSat = true
            for (cl in clauses) {
                var clSat = false
                for (lit in cl) {
                    val v = abs(lit) - 1
                    val bit = (mask ushr v) and 1 == 1
                    if ((lit > 0 && bit) || (lit < 0 && !bit)) {
                        clSat = true
                        break
                    }
                }
                if (!clSat) {
                    allSat = false
                    break
                }
            }
            if (allSat) return true
        }
        return false
    }

    @Test
    fun run100TrialSimulation() {
        val rng = Random(20261218)

        // 1) 100 random 3-SAT formulas vs independent brute-force oracle
        var satCorrect = 0
        var satCount = 0
        var unsatCount = 0
        var dratNonEmptyUnsat = 0
        var invalidModels = 0
        val satFailures = mutableListOf<String>()

        for (trial in 1..100) {
            val nVars = rng.nextInt(6, 11) // 6..10 variables
            val nClauses = (nVars * rng.nextDouble(3.5, 5.2)).toInt().coerceAtLeast(8)
            val clauses = (1..nClauses).map {
                val vars = (1..nVars).shuffled(rng).take(3)
                vars.map { v -> if (rng.nextBoolean()) v else -v }
            }

            val expectedSat = bruteForceSat(nVars, clauses)
            val solver = SingularityEngine(nVars)
            var addedAll = true
            for (cl in clauses) {
                if (!solver.addClause(cl)) {
                    addedAll = false
                    break
                }
            }
            val actualStatus = if (addedAll) solver.solve() else SatStatus.UNSAT
            val actualSat = actualStatus == SatStatus.SAT

            if (expectedSat) satCount++ else unsatCount++

            var ok = (actualStatus == SatStatus.SAT || actualStatus == SatStatus.UNSAT) && (actualSat == expectedSat)
            if (actualStatus == SatStatus.SAT) {
                val model = solver.getModel()
                if (!SingularityEngine.verifyModel(clauses, model)) {
                    ok = false
                    invalidModels++
                }
            } else if (actualStatus == SatStatus.UNSAT) {
                val proof = solver.getDratProof()
                val verified = com.example.engine.ProofVerifier.verifyDrat(nVars, clauses, intArrayOf(), proof)
                if (verified.isValid && verified.derivedEmptyClause) {
                    dratNonEmptyUnsat++
                } else {
                    ok = false
                }
            }

            if (ok) {
                satCorrect++
            } else {
                satFailures.add("Trial #$trial: n=$nVars, m=$nClauses, expected=$expectedSat, actual=$actualStatus")
            }
        }

        // 2) 100 random RuleCompiler + assumptions trials vs brute-force oracle
        var rulesCorrect = 0
        var rulesSatCount = 0
        var rulesUnsatCount = 0
        val rulesFailures = mutableListOf<String>()

        for (trial in 1..100) {
            val nSyms = rng.nextInt(4, 8)
            val names = (0 until nSyms).map { "S$it" }
            val nRules = rng.nextInt(nSyms, nSyms * 3)
            val lines = mutableListOf<String>()
            for (r in 0 until nRules) {
                when (rng.nextInt(4)) {
                    0 -> {
                        val a = names[rng.nextInt(nSyms)]
                        val b = names[rng.nextInt(nSyms)]
                        val negB = if (rng.nextBoolean()) "!" else ""
                        lines.add("$a -> $negB$b")
                    }
                    1 -> {
                        val a = names[rng.nextInt(nSyms)]
                        val b = names[rng.nextInt(nSyms)]
                        val c = names[rng.nextInt(nSyms)]
                        val l1 = (if (rng.nextBoolean()) "!" else "") + a
                        val l2 = (if (rng.nextBoolean()) "!" else "") + b
                        val l3 = (if (rng.nextBoolean()) "!" else "") + c
                        lines.add("$l1 | $l2 | $l3")
                    }
                    2 -> {
                        val a = names[rng.nextInt(nSyms)]
                        lines.add((if (rng.nextBoolean()) "!" else "") + a)
                    }
                    else -> {
                        val a = names[rng.nextInt(nSyms)]
                        val b = names[rng.nextInt(nSyms)]
                        lines.add("$a -> !$b")
                    }
                }
            }
            val rulesText = lines.joinToString("\n")
            val assumptionCount = rng.nextInt(0, 3)
            val assumptionTokens = names.shuffled(rng).take(assumptionCount).map {
                (if (rng.nextBoolean()) "!" else "") + it
            }
            val assumptionText = assumptionTokens.joinToString(", ")

            val compiler = RuleCompiler()
            val (nVars, clauses) = compiler.compile(rulesText)
            val assumptions = compiler.parseAssumptions(assumptionText)

            val expectedSat = bruteForceSat(nVars, clauses, assumptions)
            if (expectedSat) rulesSatCount++ else rulesUnsatCount++

            val solver = SingularityEngine(nVars)
            var addedAll = true
            for (cl in clauses) {
                if (!solver.addClause(cl)) {
                    addedAll = false
                    break
                }
            }
            val actualStatus = if (addedAll) solver.solve(assumptions) else SatStatus.UNSAT
            var ok = (actualStatus == SatStatus.SAT || actualStatus == SatStatus.UNSAT) &&
                ((actualStatus == SatStatus.SAT) == expectedSat)

            if (actualStatus == SatStatus.SAT) {
                val model = solver.getModel()
                if (!SingularityEngine.verifyModel(clauses, model)) ok = false
                for (a in assumptions) {
                    val v = abs(a)
                    val assignedPos = model.any { it == v }
                    if ((a > 0 && !assignedPos) || (a < 0 && assignedPos)) ok = false
                }
            }

            if (ok) rulesCorrect++ else {
                rulesFailures.add("Trial #$trial: expected=$expectedSat actual=$actualStatus assumptions=$assumptionText rules=${lines.joinToString("; ")} clauses=$clauses model=${solver.getModel().toList()} verify=${SingularityEngine.verifyModel(clauses, solver.getModel())}")
            }
        }

        // 3) 100 random HyperLogLog + MinHash streaming trials vs exact Set cardinality & Jaccard
        var hllWithin5Pct = 0
        var hllWithin1Pct = 0
        var hllExact = 0
        var hllRelErrSum = 0.0
        var hllMaxRelErr = 0.0
        var jaccardWithin010 = 0
        var jaccardAbsErrSum = 0.0

        for (trial in 1..100) {
            val sizeA = rng.nextInt(50, 500)
            val sizeB = rng.nextInt(50, 500)
            val overlap = rng.nextInt(0, minOf(sizeA, sizeB) + 1)

            val shared = (0 until overlap).map { "t${trial}_sh_$it" }
            val onlyA = (0 until (sizeA - overlap)).map { "t${trial}_a_$it" }
            val onlyB = (0 until (sizeB - overlap)).map { "t${trial}_b_$it" }

            // Duplicate some elements to test deduplication accuracy
            val streamA = (shared + onlyA + shared.take(overlap / 3)).shuffled(rng)
            val streamB = (shared + onlyB + onlyB.take((sizeB - overlap) / 4)).shuffled(rng)

            val setA = streamA.toSet()
            val setB = streamB.toSet()
            val exactCardA = setA.size
            val exactJaccard = setA.intersect(setB).size.toDouble() / setA.union(setB).size.toDouble()

            val sketchA = SketchEngine(precision = 16, sigCount = 128)
            val sketchB = SketchEngine(precision = 16, sigCount = 128)
            sketchA.ingestTexts(streamA)
            sketchB.ingestTexts(streamB)

            val estCardA = sketchA.getStreamMetrics().cardinalityEst
            val relErr = abs(estCardA - exactCardA) / exactCardA.toDouble()
            hllRelErrSum += relErr
            if (relErr > hllMaxRelErr) hllMaxRelErr = relErr
            if (relErr <= 0.05) hllWithin5Pct++
            if (relErr <= 0.01) hllWithin1Pct++
            if (abs(estCardA - exactCardA) < 0.5) hllExact++

            val estJaccard = sketchA.estimateJaccard(sketchB)
            val absErr = abs(estJaccard - exactJaccard)
            jaccardAbsErrSum += absErr
            if (absErr <= 0.10) jaccardWithin010++
        }

        val avgHllErrPct = (hllRelErrSum / 100.0) * 100.0
        val maxHllErrPct = hllMaxRelErr * 100.0
        val avgJaccardErr = jaccardAbsErrSum / 100.0

        println("=== SIMULAZIONE LOGICCORE SU 100 PROVE ===")
        println("[1] SingularityEngine (100 formule 3-SAT casuali vs oracle brute-force):")
        println("    Corrette: $satCorrect / 100 (SAT=$satCount, UNSAT=$unsatCount)")
        println("    Modelli invalidi: $invalidModels")
        println("    Prove DRAT con clausola vuota (0) su UNSAT: $dratNonEmptyUnsat / $unsatCount")
        if (satFailures.isNotEmpty()) println("    Errori: ${satFailures.joinToString(" | ")}")

        println("[2] RuleCompiler + Assunzioni (100 sistemi di regole casuali vs oracle):")
        println("    Corrette: $rulesCorrect / 100 (SAT=$rulesSatCount, UNSAT=$rulesUnsatCount)")
        if (rulesFailures.isNotEmpty()) println("    Errori: ${rulesFailures.joinToString(" | ")}")

        println("[3] SketchEngine HLL + MinHash (100 stream casuali con duplicati):")
        println("    HLL entro ±5% dal valore esatto: $hllWithin5Pct / 100")
        println("    HLL entro ±1% dal valore esatto: $hllWithin1Pct / 100")
        println("    HLL errore medio: ${"%.2f".format(avgHllErrPct)}% (max: ${"%.2f".format(maxHllErrPct)}%)")
        println("    MinHash Jaccard entro ±0.10 dal valore esatto: $jaccardWithin010 / 100")
        println("    MinHash Jaccard errore medio assoluto: ${"%.4f".format(avgJaccardErr)}")

        assertEquals("SAT 3-SAT failures: $satFailures", 100, satCorrect)
        assertEquals("Rules+Assumptions failures: $rulesFailures", 100, rulesCorrect)
    }
}
