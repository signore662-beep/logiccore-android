package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.KnowledgeItemEntity
import com.example.data.LogicCoreRepository
import com.example.data.SatRunEntity
import com.example.data.SolverMode
import com.example.engine.SatResult
import com.example.engine.StreamMetrics
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SolverUiState(
    val mode: SolverMode = SolverMode.RULES,
    val input: String = "",
    val assumptions: String = "",
    val isSolving: Boolean = false,
    val isEnumeratingModels: Boolean = false,
    val isExtractingCore: Boolean = false,
    val lastResult: SatResult? = null,
    val dratExpanded: Boolean = true,
)

data class IndexUiState(
    val inputText: String = "",
    val selectedKind: String = "NOTE",
    val searchQuery: String = "",
    val kindFilter: String = "ALL",
    val metrics: StreamMetrics = StreamMetrics(),
    val jaccardA: String = "",
    val jaccardB: String = "",
    val compareAgainstIndex: Boolean = false,
    val jaccardScore: Double? = null,
    val isSaving: Boolean = false,
)

data class SolverPreset(
    val label: String,
    val mode: SolverMode,
    val content: String,
    val assumptions: String = "",
)

class LogicCoreViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = LogicCoreRepository(application)

    private val _darkTheme = MutableStateFlow(true)
    val darkTheme: StateFlow<Boolean> = _darkTheme.asStateFlow()

    private val _solverState = MutableStateFlow(SolverUiState())
    val solverState: StateFlow<SolverUiState> = _solverState.asStateFlow()

    private val _indexState = MutableStateFlow(IndexUiState())
    val indexState: StateFlow<IndexUiState> = _indexState.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarEvents = _snackbarEvents.asSharedFlow()

    val recentItems: StateFlow<List<KnowledgeItemEntity>> = repository.recentItems
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredItems: StateFlow<List<KnowledgeItemEntity>> = combine(
        repository.recentItems,
        _indexState,
    ) { items, state ->
        items.filter { item ->
            val kindMatches = state.kindFilter == "ALL" || item.kind.equals(state.kindFilter, ignoreCase = true)
            val queryMatches = state.searchQuery.isBlank() ||
                item.content.contains(state.searchQuery, ignoreCase = true) ||
                item.kind.contains(state.searchQuery, ignoreCase = true)
            kindMatches && queryMatches
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentRuns: StateFlow<List<SatRunEntity>> = repository.recentRuns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val itemCount: StateFlow<Int> = repository.itemCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val runCount: StateFlow<Int> = repository.runCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val presets: List<SolverPreset> = listOf(
        SolverPreset(
            label = "Deploy SAT",
            mode = SolverMode.RULES,
            content = "Deploy -> Tests\nTests -> !Broken\nDeploy\n# Pipeline coerente",
        ),
        SolverPreset(
            label = "Conflitto UNSAT",
            mode = SolverMode.RULES,
            content = "Deploy -> Tests\nTests -> !Broken\nDeploy\nBroken\nLogging\nBackup -> Storage",
        ),
        SolverPreset(
            label = "Equivalenze & AND",
            mode = SolverMode.RULES,
            content = "Auth <-> Token\nAdmin & Token -> Access\nAccess | Guest\n!Guest",
        ),
        SolverPreset(
            label = "3-SAT PHP(3,2)",
            mode = SolverMode.DIMACS,
            content = "c Pigeonhole 3 piccioni in 2 buche (UNSAT)\np cnf 6 9\n1 2 0\n3 4 0\n5 6 0\n-1 -3 0\n-1 -5 0\n-3 -5 0\n-2 -4 0\n-2 -6 0\n-4 -6 0",
        ),
        SolverPreset(
            label = "3-SAT Casuale",
            mode = SolverMode.DIMACS,
            content = "p cnf 4 5\n1 2 -3 0\n-1 3 4 0\n2 -3 -4 0\n-1 -2 4 0\n1 3 4 0",
        ),
    )

    init {
        viewModelScope.launch {
            val metrics = repository.rebuildSketchFromDb()
            _indexState.update { it.copy(metrics = metrics) }
        }
    }

    fun toggleTheme() {
        _darkTheme.update { !it }
    }

    // Solver actions
    fun setSolverMode(mode: SolverMode) {
        _solverState.update { it.copy(mode = mode) }
    }

    fun setSolverInput(text: String) {
        _solverState.update { it.copy(input = text) }
    }

    fun appendSolverSnippet(snippet: String) {
        _solverState.update { state ->
            val updated = if (state.input.isEmpty() || state.input.endsWith('\n') || state.input.endsWith(' ')) {
                state.input + snippet
            } else {
                state.input + " " + snippet
            }
            state.copy(input = updated)
        }
    }

    fun setSolverAssumptions(text: String) {
        _solverState.update { it.copy(assumptions = text) }
    }

    fun toggleDratExpanded() {
        _solverState.update { it.copy(dratExpanded = !it.dratExpanded) }
    }

    fun applyPreset(preset: SolverPreset) {
        _solverState.update {
            it.copy(
                mode = preset.mode,
                input = preset.content,
                assumptions = preset.assumptions,
            )
        }
    }

    fun loadRunIntoSolver(run: SatRunEntity) {
        val mode = if (run.mode == SolverMode.DIMACS.name) SolverMode.DIMACS else SolverMode.RULES
        _solverState.update {
            it.copy(
                mode = mode,
                input = run.sourceInput,
                assumptions = run.assumptions,
            )
        }
    }

    fun runSolver() {
        val current = _solverState.value
        if (current.input.isBlank()) {
            _snackbarEvents.tryEmit("Inserisci almeno una regola o clausola valida.")
            return
        }
        viewModelScope.launch {
            _solverState.update { it.copy(isSolving = true) }
            val (result, metrics) = repository.solve(
                mode = current.mode,
                rawInput = current.input,
                rawAssumptions = current.assumptions,
            )
            _solverState.update {
                it.copy(
                    isSolving = false,
                    lastResult = result,
                    dratExpanded = true,
                )
            }
            _indexState.update { it.copy(metrics = metrics) }
            result.message?.let { _snackbarEvents.tryEmit(it) }
        }
    }

    fun extractUnsatCore() {
        val current = _solverState.value.lastResult ?: return
        viewModelScope.launch {
            _solverState.update { it.copy(isExtractingCore = true) }
            val core = repository.extractUnsatCore(current)
            _solverState.update { state ->
                val updated = state.lastResult?.copy(unsatCoreLabels = core)
                state.copy(isExtractingCore = false, lastResult = updated)
            }
            if (core.isEmpty()) {
                _snackbarEvents.tryEmit("Nessun nucleo UNSAT trovato.")
            } else {
                _snackbarEvents.tryEmit("Nucleo minimo trovato: ${core.size} regole in conflitto")
            }
        }
    }

    fun findAlternateModels() {
        val stateSnapshot = _solverState.value
        val current = stateSnapshot.lastResult ?: return
        viewModelScope.launch {
            _solverState.update { it.copy(isEnumeratingModels = true) }
            val extras = repository.findAlternateModels(
                mode = stateSnapshot.mode,
                rawInput = stateSnapshot.input,
                result = current,
                maxModels = 8,
            )
            _solverState.update { state ->
                val updated = state.lastResult?.copy(alternateModels = extras)
                state.copy(isEnumeratingModels = false, lastResult = updated)
            }
            if (extras.isEmpty()) {
                _snackbarEvents.tryEmit("Soluzione unica: nessun altro modello soddisfacente.")
            } else {
                _snackbarEvents.tryEmit("Trovate ${extras.size} soluzioni alternative!")
            }
        }
    }

    fun exportArchiveJson(onReady: (String) -> Unit) {
        viewModelScope.launch {
            val json = repository.exportArchiveJson()
            onReady(json)
        }
    }

    // Index actions
    fun setIndexInput(text: String) {
        _indexState.update { it.copy(inputText = text) }
    }

    fun setIndexKind(kind: String) {
        _indexState.update { it.copy(selectedKind = kind) }
    }

    fun setSearchQuery(query: String) {
        _indexState.update { it.copy(searchQuery = query) }
    }

    fun setKindFilter(kind: String) {
        _indexState.update { it.copy(kindFilter = kind) }
    }

    fun saveAndIndexItem() {
        val current = _indexState.value
        if (current.inputText.isBlank()) return
        viewModelScope.launch {
            _indexState.update { it.copy(isSaving = true) }
            val metrics = repository.addItem(current.selectedKind, current.inputText)
            _indexState.update {
                it.copy(
                    inputText = "",
                    metrics = metrics,
                    isSaving = false,
                )
            }
            _snackbarEvents.tryEmit("Salvato e indicizzato nello sketch")
        }
    }

    fun refreshMetrics() {
        viewModelScope.launch {
            val metrics = repository.getStreamMetrics()
            _indexState.update { it.copy(metrics = metrics) }
        }
    }

    fun setJaccardA(text: String) {
        _indexState.update { it.copy(jaccardA = text) }
    }

    fun setJaccardB(text: String) {
        _indexState.update { it.copy(jaccardB = text) }
    }

    fun setCompareAgainstIndex(enabled: Boolean) {
        _indexState.update { it.copy(compareAgainstIndex = enabled) }
    }

    fun computeJaccard() {
        val state = _indexState.value
        val listA = state.jaccardA.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val listB = state.jaccardB.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (listA.isEmpty() || (!state.compareAgainstIndex && listB.isEmpty())) {
            _snackbarEvents.tryEmit("Inserisci almeno un elemento da confrontare.")
            return
        }
        viewModelScope.launch {
            val score = repository.estimateJaccard(listA, listB, state.compareAgainstIndex)
            _indexState.update { it.copy(jaccardScore = score) }
        }
    }

    fun deleteItem(id: Long) {
        viewModelScope.launch {
            val metrics = repository.deleteItem(id)
            _indexState.update { it.copy(metrics = metrics) }
        }
    }

    fun deleteSatRun(id: Long) {
        viewModelScope.launch {
            repository.deleteSatRun(id)
        }
    }

    fun clearDatabase() {
        viewModelScope.launch {
            val metrics = repository.clearAll()
            _indexState.update {
                it.copy(
                    metrics = metrics,
                    jaccardScore = null,
                )
            }
            _solverState.update { it.copy(lastResult = null) }
            _snackbarEvents.tryEmit("Archivio svuotato e sketch azzerato")
        }
    }

    fun notifyMessage(msg: String) {
        _snackbarEvents.tryEmit(msg)
    }
}
