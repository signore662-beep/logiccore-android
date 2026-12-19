package com.example

import com.example.engine.RuleCompiler
import com.example.engine.SatStatus
import com.example.engine.SingularityEngine
import com.example.engine.SketchEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicCoreEngineTest {

    @Test
    fun ruleCompiler_deploySat_producesValidModel() {
        val compiler = RuleCompiler()
        val (nVars, clauses) = compiler.compile("Deploy -> Tests; Tests -> !Broken; Deploy")
        assertEquals(3, nVars)

        val solver = SingularityEngine(nVars)
        clauses.forEach { assertTrue(solver.addClause(it)) }

        assertEquals(SatStatus.SAT, solver.solve())
        val model = solver.getModel()
        assertTrue(SingularityEngine.verifyModel(clauses, model))

        val decoded = compiler.decodeModel(model)
        assertEquals(true, decoded["Deploy"])
        assertEquals(true, decoded["Tests"])
        assertEquals(false, decoded["Broken"])
    }

    @Test
    fun ruleCompiler_contradiction_returnsUnsatWithDratEmptyClause() {
        val compiler = RuleCompiler()
        val (nVars, clauses) = compiler.compile("Deploy -> Tests\nTests -> !Broken\nDeploy\nBroken")
        val solver = SingularityEngine(nVars)
        var addedAll = true
        for (cl in clauses) {
            if (!solver.addClause(cl)) {
                addedAll = false
                break
            }
        }
        val status = if (addedAll) solver.solve() else SatStatus.UNSAT
        assertEquals(SatStatus.UNSAT, status)
        val proof = solver.getDratProof()
        assertTrue("DRAT proof should terminate with empty clause '0'", proof.contains("0\n"))
    }

    @Test
    fun singularityEngine_pigeonhole3_2_isUnsat() {
        val dimacs = """
            c PHP(3,2)
            p cnf 6 9
            1 2 0
            3 4 0
            5 6 0
            -1 -3 0
            -1 -5 0
            -3 -5 0
            -2 -4 0
            -2 -6 0
            -4 -6 0
        """.trimIndent()
        val (nVars, clauses) = SingularityEngine.parseDimacs(dimacs)
        assertEquals(6, nVars)
        assertEquals(9, clauses.size)

        val solver = SingularityEngine(nVars)
        clauses.forEach { assertTrue(solver.addClause(it)) }

        assertEquals(SatStatus.UNSAT, solver.solve())
        assertTrue(solver.getStats().conflicts > 0 || solver.getDratProof().contains("0\n"))
    }

    @Test
    fun singularityEngine_assumptions_respected() {
        val compiler = RuleCompiler()
        val (nVars, clauses) = compiler.compile("A -> B\nB -> !C")

        val solverUnsat = SingularityEngine(nVars)
        clauses.forEach { assertTrue(solverUnsat.addClause(it)) }
        val unsatAssumptions = compiler.parseAssumptions("A, C")
        assertEquals(SatStatus.UNSAT, solverUnsat.solve(unsatAssumptions))

        val solverSat = SingularityEngine(nVars)
        clauses.forEach { assertTrue(solverSat.addClause(it)) }
        val satAssumptions = compiler.parseAssumptions("A")
        assertEquals(SatStatus.SAT, solverSat.solve(satAssumptions))
        val decoded = compiler.decodeModel(solverSat.getModel())
        assertEquals(true, decoded["A"])
        assertEquals(true, decoded["B"])
        assertEquals(false, decoded["C"])
    }

    @Test
    fun singularityEngine_deduplicatesAndDropsTautologies() {
        val solver = SingularityEngine(2)
        assertTrue(solver.addClause(listOf(1, -1, 2)))
        assertTrue(solver.addClause(listOf(1, 1, 2)))
        assertEquals(SatStatus.SAT, solver.solve())
        assertFalse(solver.getModel().isEmpty())
    }

    @Test
    fun sketchEngine_hllCardinalityAndMinHashJaccard() {
        val sketchA = SketchEngine(precision = 16, sigCount = 128)
        val sketchB = SketchEngine(precision = 16, sigCount = 128)

        val itemsA = (0 until 200).map { "item_$it" }
        val itemsB = (100 until 300).map { "item_$it" }

        sketchA.ingestTexts(itemsA)
        sketchB.ingestTexts(itemsB)

        val metricsA = sketchA.getStreamMetrics()
        assertTrue("Cardinality ${metricsA.cardinalityEst} should be close to 200", metricsA.cardinalityEst in 180.0..220.0)
        assertTrue(metricsA.activeBuckets > 180)
        assertTrue(metricsA.fillFactor > 0.0)
        assertTrue(metricsA.avgRank >= 1.0)

        // True Jaccard = 100 / 300 = 0.333
        val estJaccard = sketchA.estimateJaccard(sketchB)
        assertTrue("Estimated Jaccard $estJaccard should be near 0.333", estJaccard in 0.15..0.55)

        // Merge should yield ~300 unique items
        sketchA.mergeSketch(sketchB)
        val mergedMetrics = sketchA.getStreamMetrics()
        assertTrue("Merged cardinality ${mergedMetrics.cardinalityEst} should be close to 300", mergedMetrics.cardinalityEst in 270.0..330.0)
        assertTrue("Std error for p=16 should be ~0.41%", mergedMetrics.standardErrorPct in 0.35..0.45)
    }

    @Test
    fun proofVerifier_acceptsValidDratAndRejectsTampered() {
        val dimacs = """
            p cnf 6 9
            1 2 0
            3 4 0
            5 6 0
            -1 -3 0
            -1 -5 0
            -3 -5 0
            -2 -4 0
            -2 -6 0
            -4 -6 0
        """.trimIndent()
        val (nVars, clauses) = SingularityEngine.parseDimacs(dimacs)
        val solver = SingularityEngine(nVars)
        clauses.forEach { assertTrue(solver.addClause(it)) }
        assertEquals(SatStatus.UNSAT, solver.solve())
        val proof = solver.getDratProof()

        val valid = com.example.engine.ProofVerifier.verifyDrat(nVars, clauses, intArrayOf(), proof)
        assertTrue("Valid PHP(3,2) DRAT proof must verify: ${valid.message}", valid.isValid)
        assertTrue(valid.derivedEmptyClause)

        val nonImpliedClauses = listOf(listOf(1, 2), listOf(-1, -2))
        val tampered = com.example.engine.ProofVerifier.verifyDrat(2, nonImpliedClauses, intArrayOf(), "1 0\n0\n")
        assertFalse("Tampered proof must fail RUP check", tampered.isValid)
    }

    @Test
    fun unsatCore_isolatesOnlyConflictingRules() {
        val rules = """
            Deploy -> Tests
            Tests -> !Broken
            Deploy
            Broken
            Logging
            Backup -> Storage
        """.trimIndent()
        val compiler = RuleCompiler()
        val compiled = compiler.compileWithLabels(rules)
        val core = SingularityEngine.findMinimalUnsatCore(
            nVars = compiled.nVars,
            clauses = compiled.clauses,
            labels = compiled.clauseLabels,
        )
        assertTrue("Core must contain Deploy", core.contains("Deploy"))
        assertTrue("Core must contain Broken", core.contains("Broken"))
        assertTrue("Core must contain Deploy -> Tests", core.contains("Deploy -> Tests"))
        assertTrue("Core must contain Tests -> !Broken", core.contains("Tests -> !Broken"))
        assertFalse("Core must exclude unrelated Logging", core.contains("Logging"))
        assertFalse("Core must exclude unrelated Backup -> Storage", core.contains("Backup -> Storage"))
    }

    @Test
    fun ruleCompiler_supportsEquivalenceAndConjunction() {
        val compiler = RuleCompiler()
        val compiled = compiler.compileWithLabels("Auth <-> Token\nAdmin & Token -> Access\nAuth\nAdmin")
        val solver = SingularityEngine(compiled.nVars)
        compiled.clauses.forEach { assertTrue(solver.addClause(it)) }
        assertEquals(SatStatus.SAT, solver.solve())
        val decoded = compiler.decodeModel(solver.getModel())
        assertEquals(true, decoded["Auth"])
        assertEquals(true, decoded["Token"])
        assertEquals(true, decoded["Admin"])
        assertEquals(true, decoded["Access"])
    }

    @Test
    fun enumerateModels_findsDistinctValidSolutions() {
        val compiler = RuleCompiler()
        val compiled = compiler.compileWithLabels("A | B\n!C")
        val solver = SingularityEngine(compiled.nVars)
        compiled.clauses.forEach { assertTrue(solver.addClause(it)) }
        assertEquals(SatStatus.SAT, solver.solve())
        val seed = solver.getModel()
        val extras = SingularityEngine.enumerateModels(
            nVars = compiled.nVars,
            clauses = compiled.clauses,
            seedModel = seed,
            maxModels = 8,
        )
        // Total satisfying assignments for (A | B) & !C = 3 (T/F, F/T, T/T), so 2 alternates besides seed
        assertEquals(2, extras.size)
        val allDistinct = (listOf(seed) + extras).map { it.toList() }.toSet()
        assertEquals(3, allDistinct.size)
    }
}
