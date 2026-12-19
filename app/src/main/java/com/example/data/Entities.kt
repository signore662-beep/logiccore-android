package com.example.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "knowledge_items",
    indices = [Index(value = ["kind"], name = "idx_items_kind")],
)
data class KnowledgeItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val content: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
)

@Entity(tableName = "sat_runs")
data class SatRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "n_vars") val nVars: Int,
    @ColumnInfo(name = "clauses_json") val clausesJson: String,
    @ColumnInfo(name = "source_input") val sourceInput: String,
    val mode: String, // "RULES" or "DIMACS"
    val assumptions: String,
    val status: String,
    val conflicts: Long,
    val restarts: Long,
    val propagations: Long,
    @ColumnInfo(name = "active_learnts") val activeLearnts: Int,
    @ColumnInfo(name = "elapsed_ms") val elapsedMs: Long,
    @ColumnInfo(name = "drat_proof") val dratProof: String,
    @ColumnInfo(name = "assignment_json") val assignmentJson: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
)
