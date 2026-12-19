package com.example.engine

import kotlin.math.abs

data class CompiledRuleSet(
    val nVars: Int,
    val clauses: List<List<Int>>,
    val clauseLabels: List<String>,
)

/**
 * Pure Kotlin port of RuleCompiler from logic_engine.py, extended with:
 *  - A <-> B        (equivalence: (!A | B) and (!B | A))
 *  - A & B -> C     (conjunction on LHS: !A | !B | C)
 *  - A -> B         (implication: !A | B)
 *  - A -> !B        (mutual exclusion)
 *  - A | B | !C     (disjunction)
 *  - !A or -A       (unit negative)
 *  - A              (unit positive)
 *  - # comment      (ignored)
 */
class RuleCompiler {
    private val symToId = LinkedHashMap<String, Int>()
    private val idToSym = LinkedHashMap<Int, String>()

    private fun getOrCreateVar(rawName: String): Int {
        val name = rawName.trim()
        require(name.isNotEmpty()) { "Empty symbol name" }
        return symToId.getOrPut(name) {
            val vid = symToId.size + 1
            idToSym[vid] = name
            vid
        }
    }

    private fun parseLiteral(rawToken: String): Int {
        val token = rawToken.trim()
        if (token.startsWith('!') || token.startsWith('-')) {
            val inner = token.substring(1).trim()
            return -getOrCreateVar(inner)
        }
        return getOrCreateVar(token)
    }

    fun compile(rulesText: String): Pair<Int, List<List<Int>>> {
        val set = compileWithLabels(rulesText)
        return Pair(set.nVars, set.clauses)
    }

    fun compileWithLabels(rulesText: String): CompiledRuleSet {
        val clauses = ArrayList<List<Int>>()
        val labels = ArrayList<String>()
        val segments = rulesText.split(Regex("[;\\n]+"))
        for (rawLine in segments) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#')) continue

            when {
                line.contains("<->") -> {
                    val parts = line.split("<->", limit = 2)
                    val lhs = parts[0].trim()
                    val rhs = parts[1].trim()
                    if (lhs.isNotEmpty() && rhs.isNotEmpty()) {
                        val a = parseLiteral(lhs)
                        val b = parseLiteral(rhs)
                        clauses.add(listOf(-a, b))
                        labels.add(line)
                        clauses.add(listOf(-b, a))
                        labels.add(line)
                    }
                }

                line.contains("->") -> {
                    val parts = line.split("->", limit = 2)
                    val lhs = parts[0].trim()
                    val rhs = parts[1].trim()
                    if (lhs.isNotEmpty() && rhs.isNotEmpty()) {
                        val lhsLits = lhs.split('&')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .mapNotNull { runCatching { -parseLiteral(it) }.getOrNull() }
                        val rhsLit = runCatching { parseLiteral(rhs) }.getOrNull()
                        if (lhsLits.isNotEmpty() && rhsLit != null) {
                            clauses.add(lhsLits + rhsLit)
                            labels.add(line)
                        }
                    }
                }

                else -> {
                    val lits = line.split('|')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .mapNotNull { runCatching { parseLiteral(it) }.getOrNull() }
                    if (lits.isNotEmpty()) {
                        clauses.add(lits)
                        labels.add(line)
                    }
                }
            }
        }
        return CompiledRuleSet(
            nVars = symToId.size,
            clauses = clauses,
            clauseLabels = labels,
        )
    }

    fun parseAssumptions(text: String): IntArray {
        if (text.isBlank()) return intArrayOf()
        val result = ArrayList<Int>()
        for (raw in text.split(Regex("[,;\\s]+"))) {
            val token = raw.trim()
            if (token.isEmpty()) continue
            val isNeg = token.startsWith('!') || token.startsWith('-')
            val name = if (isNeg) token.substring(1).trim() else token
            val id = symToId[name] ?: continue
            result.add(if (isNeg) -id else id)
        }
        return result.toIntArray()
    }

    fun decodeModel(model: IntArray): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>(model.size)
        for (lit in model) {
            val sym = idToSym[abs(lit)] ?: continue
            out[sym] = lit > 0
        }
        return out
    }
}
