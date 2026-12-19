package com.example.data

import android.content.Context
import com.example.engine.ProofVerifier
import com.example.engine.RuleCompiler
import com.example.engine.SatResult
import com.example.engine.SatStatus
import com.example.engine.SingularityEngine
import com.example.engine.SketchEngine
import com.example.engine.StreamMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SolverMode {
    RULES,
    DIMACS,
}

/**
 * Kotlin equivalent of UnifiedLogicEngine combining:
 * - Room SQLite WAL persistence (knowledge_items + sat_runs)
 * - HyperLogLog (p=16, m=65536) + MinHash (128 seeds) streaming sketch
 * - SingularityEngine CDCL SAT solver with DRAT proof output (last_proof.drat)
 * - Independent RUP/DRAT ProofVerifier, MUS unsat-core extractor & model enumerator
 */
class LogicCoreRepository(
    context: Context,
    private val dao: LogicCoreDao = LogicCoreDatabase.getInstance(context).dao(),
) {
    private val proofFile = File(context.filesDir, "last_proof.drat")
    private val sketch = SketchEngine(precision = 16, sigCount = 128)
    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    val recentItems: Flow<List<KnowledgeItemEntity>> = dao.observeRecentItems(150)
    val recentRuns: Flow<List<SatRunEntity>> = dao.observeRecentRuns(100)
    val itemCount: Flow<Int> = dao.observeItemCount()
    val runCount: Flow<Int> = dao.observeRunCount()

    private fun nowIso(): String = synchronized(isoFormat) { isoFormat.format(Date()) }

    suspend fun rebuildSketchFromDb(): StreamMetrics = withContext(Dispatchers.Default) {
        val contents = dao.getAllItemContents()
        sketch.reset()
        sketch.ingestTexts(contents)
        sketch.getStreamMetrics()
    }

    suspend fun addItem(kind: String, rawContent: String): StreamMetrics = withContext(Dispatchers.IO) {
        val content = rawContent.trim()
        dao.insertItem(
            KnowledgeItemEntity(
                kind = kind.uppercase(Locale.ROOT),
                content = content,
                createdAt = nowIso(),
            )
        )
        withContext(Dispatchers.Default) {
            sketch.ingestTexts(listOf(content))
            sketch.getStreamMetrics()
        }
    }

    suspend fun deleteItem(id: Long): StreamMetrics = withContext(Dispatchers.IO) {
        dao.deleteItemById(id)
        rebuildSketchFromDb()
    }

    suspend fun deleteSatRun(id: Long) = withContext(Dispatchers.IO) {
        dao.deleteSatRunById(id)
    }

    suspend fun clearAll(): StreamMetrics = withContext(Dispatchers.IO) {
        dao.clearItems()
        dao.clearSatRuns()
        proofFile.delete()
        sketch.reset()
        sketch.getStreamMetrics()
    }

    suspend fun getStreamMetrics(): StreamMetrics = withContext(Dispatchers.Default) {
        sketch.getStreamMetrics()
    }

    suspend fun estimateJaccard(
        textsA: List<String>,
        textsB: List<String>,
        compareAgainstIndex: Boolean,
    ): Double = withContext(Dispatchers.Default) {
        val sketchA = SketchEngine(precision = 16, sigCount = 128)
        sketchA.ingestTexts(textsA.filter { it.isNotBlank() })
        if (compareAgainstIndex) {
            sketchA.estimateJaccard(sketch)
        } else {
            val sketchB = SketchEngine(precision = 16, sigCount = 128)
            sketchB.ingestTexts(textsB.filter { it.isNotBlank() })
            sketchA.estimateJaccard(sketchB)
        }
    }

    suspend fun solve(
        mode: SolverMode,
        rawInput: String,
        rawAssumptions: String,
    ): Pair<SatResult, StreamMetrics> = withContext(Dispatchers.Default) {
        val startNs = System.nanoTime()
        val input = rawInput.trim()

        val result: SatResult = when (mode) {
            SolverMode.RULES -> {
                val compiler = RuleCompiler()
                val compiled = compiler.compileWithLabels(input)
                if (compiled.nVars == 0 || compiled.clauses.isEmpty()) {
                    return@withContext Pair(
                        SatResult(status = SatStatus.ERROR, message = "Nessuna regola valida trovata."),
                        sketch.getStreamMetrics(),
                    )
                }
                val assumptions = compiler.parseAssumptions(rawAssumptions)
                executeCnf(compiled.nVars, compiled.clauses, compiled.clauseLabels, assumptions, compiler)
            }

            SolverMode.DIMACS -> {
                val (nVars, clauses) = SingularityEngine.parseDimacs(input)
                if (nVars == 0 || clauses.isEmpty()) {
                    return@withContext Pair(
                        SatResult(status = SatStatus.ERROR, message = "Formula DIMACS non valida o vuota."),
                        sketch.getStreamMetrics(),
                    )
                }
                val labels = clauses.map { it.joinToString(" ") + " 0" }
                val assumptions = rawAssumptions
                    .split(Regex("[,;\\s]+"))
                    .mapNotNull { it.trim().toIntOrNull() }
                    .filter { it != 0 }
                    .toIntArray()
                executeCnf(nVars, clauses, labels, assumptions, null)
            }
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val finalResult = result.copy(elapsedMs = elapsedMs)

        val clausesJson = encodeClausesJson(finalResult.clauses)
        val assignmentJson = encodeAssignmentJson(finalResult.assignment)
        val timestamp = nowIso()

        withContext(Dispatchers.IO) {
            dao.insertSatRun(
                SatRunEntity(
                    nVars = finalResult.nVars,
                    clausesJson = clausesJson,
                    sourceInput = input,
                    mode = mode.name,
                    assumptions = rawAssumptions.trim(),
                    status = finalResult.status.name,
                    conflicts = finalResult.stats.conflicts,
                    restarts = finalResult.stats.restarts,
                    propagations = finalResult.stats.propagations,
                    activeLearnts = finalResult.stats.activeLearnts,
                    elapsedMs = elapsedMs,
                    dratProof = finalResult.dratProof,
                    assignmentJson = assignmentJson,
                    createdAt = timestamp,
                )
            )
            val summary = "${input.replace('\n', ';').take(120)} => ${finalResult.status.name}"
            dao.insertItem(
                KnowledgeItemEntity(
                    kind = "SAT",
                    content = summary,
                    createdAt = timestamp,
                )
            )
            sketch.ingestTexts(listOf(summary))
        }

        Pair(finalResult, sketch.getStreamMetrics())
    }

    suspend fun extractUnsatCore(result: SatResult): List<String> = withContext(Dispatchers.Default) {
        if (result.status != SatStatus.UNSAT || result.clauses.isEmpty()) return@withContext emptyList()
        SingularityEngine.findMinimalUnsatCore(
            nVars = result.nVars,
            clauses = result.clauses,
            labels = result.clauseLabels,
            assumptions = result.assumptions,
        )
    }

    suspend fun findAlternateModels(
        mode: SolverMode,
        rawInput: String,
        result: SatResult,
        maxModels: Int = 8,
    ): List<Map<String, Boolean>> = withContext(Dispatchers.Default) {
        if (result.status != SatStatus.SAT || result.clauses.isEmpty()) return@withContext emptyList()
        val compiler = if (mode == SolverMode.RULES) {
            RuleCompiler().also { it.compileWithLabels(rawInput.trim()) }
        } else {
            null
        }
        val extraModels = SingularityEngine.enumerateModels(
            nVars = result.nVars,
            clauses = result.clauses,
            assumptions = result.assumptions,
            seedModel = result.model,
            maxModels = maxModels,
        )
        extraModels.map { model ->
            if (compiler != null) {
                compiler.decodeModel(model)
            } else {
                LinkedHashMap<String, Boolean>(model.size).apply {
                    for (lit in model) {
                        val v = kotlin.math.abs(lit)
                        put("x$v", lit > 0)
                    }
                }
            }
        }
    }

    suspend fun exportArchiveJson(): String = withContext(Dispatchers.IO) {
        val items = dao.observeRecentItems(500).first()
        val runs = dao.observeRecentRuns(500).first()
        val root = JSONObject()
        root.put("app", "LogicCore")
        root.put("exported_at", nowIso())

        val itemsArr = JSONArray()
        for (it in items) {
            itemsArr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("kind", it.kind)
                    .put("content", it.content)
                    .put("created_at", it.createdAt),
            )
        }
        root.put("knowledge_items", itemsArr)

        val runsArr = JSONArray()
        for (r in runs) {
            runsArr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("mode", r.mode)
                    .put("n_vars", r.nVars)
                    .put("status", r.status)
                    .put("conflicts", r.conflicts)
                    .put("restarts", r.restarts)
                    .put("propagations", r.propagations)
                    .put("elapsed_ms", r.elapsedMs)
                    .put("source_input", r.sourceInput)
                    .put("assumptions", r.assumptions)
                    .put("drat_proof", r.dratProof)
                    .put("created_at", r.createdAt),
            )
        }
        root.put("sat_runs", runsArr)
        root.toString(2)
    }

    private fun executeCnf(
        nVars: Int,
        clauses: List<List<Int>>,
        clauseLabels: List<String>,
        assumptions: IntArray,
        compiler: RuleCompiler?,
    ): SatResult {
        val solver = SingularityEngine(nVars = nVars, proofFile = proofFile)
        var addedAll = true
        for (clause in clauses) {
            if (!solver.addClause(clause)) {
                addedAll = false
                break
            }
        }
        val status = if (addedAll) solver.solve(assumptions) else SatStatus.UNSAT
        val stats = solver.getStats()
        val proof = solver.getDratProof()
        val model = if (status == SatStatus.SAT) solver.getModel() else intArrayOf()
        val modelVerified = if (status == SatStatus.SAT) {
            SingularityEngine.verifyModel(clauses, model)
        } else {
            false
        }
        val proofVerification = if (status == SatStatus.UNSAT) {
            ProofVerifier.verifyDrat(
                nVars = nVars,
                originalClauses = clauses,
                assumptions = assumptions,
                dratProof = proof,
            )
        } else {
            null
        }
        val unsatCore = if (status == SatStatus.UNSAT && clauses.size <= 60) {
            SingularityEngine.findMinimalUnsatCore(
                nVars = nVars,
                clauses = clauses,
                labels = clauseLabels,
                assumptions = assumptions,
            )
        } else {
            emptyList()
        }
        val assignment = if (status == SatStatus.SAT) {
            if (compiler != null) {
                compiler.decodeModel(model)
            } else {
                LinkedHashMap<String, Boolean>(model.size).apply {
                    for (lit in model) {
                        val v = kotlin.math.abs(lit)
                        put("x$v", lit > 0)
                    }
                }
            }
        } else {
            emptyMap()
        }
        return SatResult(
            status = status,
            model = model,
            stats = stats,
            dratProof = proof,
            nVars = nVars,
            clauses = clauses,
            clauseLabels = clauseLabels,
            assumptions = assumptions,
            assignment = assignment,
            modelVerified = modelVerified,
            proofVerification = proofVerification,
            unsatCoreLabels = unsatCore,
        )
    }

    private fun encodeClausesJson(clauses: List<List<Int>>): String {
        val arr = JSONArray()
        for (cl in clauses) {
            val inner = JSONArray()
            for (lit in cl) inner.put(lit)
            arr.put(inner)
        }
        return arr.toString()
    }

    private fun encodeAssignmentJson(assignment: Map<String, Boolean>): String {
        val obj = JSONObject()
        for ((k, v) in assignment) {
            obj.put(k, v)
        }
        return obj.toString()
    }
}
