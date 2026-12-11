package com.example.viewmodel

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.RegexRepository
import com.example.data.SavedPatternEntity
import com.example.model.AppSettings
import com.example.model.AppThemeData
import com.example.model.CaptureGroup
import com.example.model.MatchResultItem
import com.example.model.PrebuiltPattern
import com.example.model.RegexFlag
import com.example.model.TutorialData
import com.example.model.TutorialLesson
import com.example.util.SafeRegex
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.regex.PatternSyntaxException

data class RegexEvaluationState(
    val pattern: String = "",
    val testString: String = "",
    val replaceString: String = "",
    val flags: Set<RegexFlag> = setOf(RegexFlag.GLOBAL, RegexFlag.CASE_INSENSITIVE),
    val isReplaceMode: Boolean = false,
    val matches: List<MatchResultItem> = emptyList(),
    val replaceOutput: String = "",
    val error: String? = null,
    val isEvaluating: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repository: RegexRepository
    private val prefs = application.getSharedPreferences("regex_lab_prefs", Context.MODE_PRIVATE)

    private val _regexState = MutableStateFlow(RegexEvaluationState())
    val regexState: StateFlow<RegexEvaluationState> = _regexState.asStateFlow()

    private var evalJob: Job? = null
    private var persistJob: Job? = null

    // Selected navigation tab (0 = Tester, 1 = Cheat Sheet, 2 = Tutorials, 3 = Saved / History)
    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab.asStateFlow()

    // Active tutorial lesson
    private val _activeTutorialIndex = MutableStateFlow(prefs.getInt("saved_tutorial_index", 0))
    val activeTutorialIndex: StateFlow<Int> = _activeTutorialIndex.asStateFlow()

    private val _tutorialInputPattern = MutableStateFlow(
        TutorialData.lessons.getOrNull(prefs.getInt("saved_tutorial_index", 0))?.initialPattern ?: ""
    )
    val tutorialInputPattern: StateFlow<String> = _tutorialInputPattern.asStateFlow()

    private val _showHint = MutableStateFlow(false)
    val showHint: StateFlow<Boolean> = _showHint.asStateFlow()

    // Cheat Sheet scroll position memory
    var cheatSheetFirstVisibleIndex: Int = prefs.getInt("cheat_sheet_index", 0)
        private set
    var cheatSheetFirstVisibleOffset: Int = prefs.getInt("cheat_sheet_offset", 0)
        private set

    fun updateCheatSheetScroll(index: Int, offset: Int) {
        cheatSheetFirstVisibleIndex = index
        cheatSheetFirstVisibleOffset = offset
        prefs.edit().putInt("cheat_sheet_index", index).putInt("cheat_sheet_offset", offset).apply()
    }

    private val _appSettings = MutableStateFlow(loadSettingsFromPrefs())
    val appSettings: StateFlow<AppSettings> = _appSettings.asStateFlow()

    private fun loadSettingsFromPrefs(): AppSettings {
        return AppSettings(
            themeId = prefs.getString("theme_id", "gradient_indigo_purple") ?: "gradient_indigo_purple",
            hideCheatSheet = prefs.getBoolean("hide_cheat_sheet", false),
            hideTutorials = prefs.getBoolean("hide_tutorials", false),
            hideSaved = prefs.getBoolean("hide_saved", false),
            hideAllBottomBar = prefs.getBoolean("hide_all_bottom_bar", false),
            hideSaveButton = prefs.getBoolean("hide_save_button", false)
        )
    }

    fun updateTheme(themeId: String) {
        prefs.edit().putString("theme_id", themeId).apply()
        _appSettings.value = _appSettings.value.copy(themeId = themeId)
    }

    fun updateHideCheatSheet(hide: Boolean) {
        prefs.edit().putBoolean("hide_cheat_sheet", hide).apply()
        _appSettings.value = _appSettings.value.copy(hideCheatSheet = hide)
    }

    fun updateHideTutorials(hide: Boolean) {
        prefs.edit().putBoolean("hide_tutorials", hide).apply()
        _appSettings.value = _appSettings.value.copy(hideTutorials = hide)
    }

    fun updateHideSaved(hide: Boolean) {
        prefs.edit().putBoolean("hide_saved", hide).apply()
        _appSettings.value = _appSettings.value.copy(hideSaved = hide)
    }

    fun updateHideAllBottomBar(hide: Boolean) {
        prefs.edit().putBoolean("hide_all_bottom_bar", hide).apply()
        _appSettings.value = _appSettings.value.copy(hideAllBottomBar = hide)
    }

    fun updateHideSaveButton(hide: Boolean) {
        prefs.edit().putBoolean("hide_save_button", hide).apply()
        _appSettings.value = _appSettings.value.copy(hideSaveButton = hide)
    }

    init {
        val dao = AppDatabase.getDatabase(application).regexDao()
        repository = RegexRepository(dao)

        val savedFlagsStr = prefs.getString("saved_flags", "gi") ?: "gi"
        val initialFlags = parseFlags(savedFlagsStr)
        _regexState.value = _regexState.value.copy(
            flags = initialFlags,
            pattern = prefs.getString("session_pattern", "") ?: "",
            testString = prefs.getString("session_text", "") ?: "",
            replaceString = prefs.getString("session_replace", "") ?: "",
            isReplaceMode = prefs.getBoolean("session_replace_mode", false)
        )

        // Clean up any historical duplicate entries in database
        viewModelScope.launch {
            repository.deleteDuplicateHistory()
        }

        // Initial regex evaluation
        evaluateRegex()
    }

    private fun parseFlags(flagsStr: String): Set<RegexFlag> {
        val set = mutableSetOf<RegexFlag>()
        if (flagsStr.contains('g')) set.add(RegexFlag.GLOBAL)
        if (flagsStr.contains('i')) set.add(RegexFlag.CASE_INSENSITIVE)
        if (flagsStr.contains('m')) set.add(RegexFlag.MULTILINE)
        if (flagsStr.contains('s')) set.add(RegexFlag.SINGLELINE)
        return set
    }

    private fun saveFlags(flags: Set<RegexFlag>) {
        val flagsStr = flags.map { it.code }.joinToString("")
        prefs.edit().putString("saved_flags", flagsStr).apply()
    }

    val savedPatterns: StateFlow<List<SavedPatternEntity>> = repository.savedPatterns
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val tutorialProgress = repository.tutorialProgress
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun setTab(index: Int) {
        _selectedTab.value = index
    }

    fun updatePattern(newPattern: String) {
        _regexState.value = _regexState.value.copy(pattern = newPattern)
        evaluateRegex()
        persistSession()
    }

    fun updateTestString(newText: String) {
        _regexState.value = _regexState.value.copy(testString = newText)
        evaluateRegex()
        persistSession()
    }

    fun updateReplaceString(newReplace: String) {
        _regexState.value = _regexState.value.copy(replaceString = newReplace)
        evaluateRegex()
        persistSession()
    }

    private fun persistSession() {
        persistJob?.cancel()
        persistJob = viewModelScope.launch {
            delay(400)
            val s = _regexState.value
            prefs.edit()
                .putString("session_pattern", s.pattern)
                .putString("session_text", s.testString.take(200_000))
                .putString("session_replace", s.replaceString)
                .putBoolean("session_replace_mode", s.isReplaceMode)
                .apply()
        }
    }

    fun commitCurrentSessionToHistory() {
        viewModelScope.launch {
            val currentState = _regexState.value
            if (currentState.pattern.isNotBlank() || currentState.testString.isNotBlank()) {
                val flagCodes = currentState.flags.map { it.code }.joinToString("")
                val title = if (currentState.pattern.isNotBlank()) {
                    "/${currentState.pattern}/"
                } else {
                    "Snippet: ${currentState.testString.replace("\n", " ").take(25)}"
                }

                val currentHistory = savedPatterns.value.filter { it.category == "History" }
                val exactMatch = currentHistory.firstOrNull {
                    it.pattern == currentState.pattern &&
                    it.flags == flagCodes &&
                    it.testString == currentState.testString &&
                    it.replaceString == currentState.replaceString
                }

                if (exactMatch != null) {
                    repository.savePattern(
                        exactMatch.copy(
                            title = title,
                            timestamp = System.currentTimeMillis()
                        )
                    )
                } else {
                    repository.savePattern(
                        SavedPatternEntity(
                            title = title,
                            pattern = currentState.pattern,
                            flags = flagCodes,
                            testString = currentState.testString,
                            replaceString = currentState.replaceString,
                            category = "History",
                            timestamp = System.currentTimeMillis()
                        )
                    )
                }
                repository.deleteDuplicateHistory()
            }
        }
    }

    fun clearTestString() {
        commitCurrentSessionToHistory()
        updateTestString("")
    }

    fun clearPattern() {
        commitCurrentSessionToHistory()
        updatePattern("")
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            repository.clearAllHistory()
        }
    }

    fun toggleFlag(flag: RegexFlag) {
        val currentFlags = _regexState.value.flags.toMutableSet()
        if (currentFlags.contains(flag)) {
            currentFlags.remove(flag)
        } else {
            currentFlags.add(flag)
        }
        _regexState.value = _regexState.value.copy(flags = currentFlags)
        saveFlags(currentFlags)
        evaluateRegex()
    }

    fun toggleReplaceMode(enabled: Boolean) {
        _regexState.value = _regexState.value.copy(isReplaceMode = enabled)
        evaluateRegex()
        persistSession()
    }

    fun loadPrebuiltPattern(prebuilt: PrebuiltPattern) {
        commitCurrentSessionToHistory()
        val flagsSet = mutableSetOf<RegexFlag>()
        if (prebuilt.flags.contains('g')) flagsSet.add(RegexFlag.GLOBAL)
        if (prebuilt.flags.contains('i')) flagsSet.add(RegexFlag.CASE_INSENSITIVE)
        if (prebuilt.flags.contains('m')) flagsSet.add(RegexFlag.MULTILINE)
        if (prebuilt.flags.contains('s')) flagsSet.add(RegexFlag.SINGLELINE)

        _regexState.value = _regexState.value.copy(
            pattern = prebuilt.pattern,
            testString = prebuilt.sampleText,
            replaceString = prebuilt.replacePattern,
            isReplaceMode = prebuilt.replacePattern.isNotEmpty(),
            flags = flagsSet
        )
        saveFlags(flagsSet)
        evaluateRegex()
        persistSession()
        _selectedTab.value = 0 // Switch to tester screen
    }

    fun loadCustomPattern(title: String, pattern: String, flagsStr: String, testStr: String, replaceStr: String) {
        commitCurrentSessionToHistory()
        val flagsSet = mutableSetOf<RegexFlag>()
        if (flagsStr.contains('g')) flagsSet.add(RegexFlag.GLOBAL)
        if (flagsStr.contains('i')) flagsSet.add(RegexFlag.CASE_INSENSITIVE)
        if (flagsStr.contains('m')) flagsSet.add(RegexFlag.MULTILINE)
        if (flagsStr.contains('s')) flagsSet.add(RegexFlag.SINGLELINE)

        _regexState.value = _regexState.value.copy(
            pattern = pattern,
            testString = testStr,
            replaceString = replaceStr,
            isReplaceMode = replaceStr.isNotEmpty(),
            flags = flagsSet
        )
        saveFlags(flagsSet)
        evaluateRegex()
        persistSession()
        _selectedTab.value = 0
    }

    fun saveCurrentPattern(title: String, category: String) {
        viewModelScope.launch {
            val currentState = _regexState.value
            val flagCodes = currentState.flags.map { it.code }.joinToString("")
            repository.savePattern(
                SavedPatternEntity(
                    title = title.ifEmpty { "Untitled Pattern" },
                    pattern = currentState.pattern,
                    flags = flagCodes,
                    testString = currentState.testString,
                    replaceString = currentState.replaceString,
                    category = category
                )
            )
        }
    }

    fun deleteSavedPattern(id: Long) {
        viewModelScope.launch {
            repository.deletePattern(id)
        }
    }

    private class EvalOutcome(
        val matches: List<MatchResultItem>,
        val replaceOutput: String,
        val error: String?
    )

    private fun computeRegex(
        patternStr: String,
        testStr: String,
        replaceStr: String,
        flags: Set<RegexFlag>,
        replaceMode: Boolean
    ): EvalOutcome {
        return try {
            val regex = Regex(patternStr, flags.mapNotNull { it.option }.toSet())
            val isGlobal = flags.contains(RegexFlag.GLOBAL)

            val matchSequence = if (isGlobal) {
                regex.findAll(testStr)
            } else {
                listOfNotNull(regex.find(testStr)).asSequence()
            }

            val matchResults = matchSequence.mapIndexed { idx, match ->
                val captureGroups = match.groups.mapIndexedNotNull { gIdx, group ->
                    if (group != null) {
                        CaptureGroup(
                            index = gIdx,
                            name = null,
                            value = group.value,
                            range = group.range
                        )
                    } else null
                }
                MatchResultItem(
                    matchIndex = idx,
                    value = match.value,
                    range = match.range,
                    groups = captureGroups
                )
            }.toList()

            val replaceRes = try {
                if (replaceMode) {
                    if (replaceStr.isEmpty()) {
                        testStr
                    } else if (isGlobal) {
                        regex.replace(testStr, replaceStr)
                    } else {
                        regex.replaceFirst(testStr, replaceStr)
                    }
                } else ""
            } catch (e: Exception) {
                "Replace Error: ${e.localizedMessage}"
            }

            EvalOutcome(matchResults, replaceRes, null)
        } catch (e: PatternSyntaxException) {
            EvalOutcome(emptyList(), "", "Syntax Error: ${e.description ?: e.message}")
        } catch (e: StackOverflowError) {
            EvalOutcome(emptyList(), "", "Pattern is too complex for the regex engine.")
        } catch (e: Exception) {
            EvalOutcome(emptyList(), "", e.localizedMessage ?: "Invalid Regex Expression")
        }
    }

    private fun evaluateRegex() {
        evalJob?.cancel()
        val s = _regexState.value

        if (s.pattern.isEmpty()) {
            _regexState.update {
                it.copy(matches = emptyList(), replaceOutput = s.testString, error = null, isEvaluating = false)
            }
            return
        }

        _regexState.update { it.copy(isEvaluating = true) }
        evalJob = viewModelScope.launch {
            val outcome = SafeRegex.run {
                computeRegex(s.pattern, s.testString, s.replaceString, s.flags, s.isReplaceMode)
            }
            _regexState.update {
                if (outcome != null) {
                    it.copy(
                        matches = outcome.matches,
                        replaceOutput = outcome.replaceOutput,
                        error = outcome.error,
                        isEvaluating = false
                    )
                } else {
                    it.copy(
                        matches = emptyList(),
                        replaceOutput = "",
                        error = "Timed out. Pattern may cause catastrophic backtracking (e.g. nested quantifiers like (a+)+).",
                        isEvaluating = false
                    )
                }
            }
        }
    }

    // Tutorial methods
    fun selectTutorialLesson(index: Int) {
        if (index in TutorialData.lessons.indices) {
            _activeTutorialIndex.value = index
            prefs.edit().putInt("saved_tutorial_index", index).apply()
            val lesson = TutorialData.lessons[index]
            _tutorialInputPattern.value = lesson.initialPattern
            _showHint.value = false
        }
    }

    fun updateTutorialPattern(pattern: String) {
        _tutorialInputPattern.value = pattern
    }

    fun toggleTutorialHint() {
        _showHint.value = !_showHint.value
    }

    fun submitTutorialSolution() {
        val currentLesson = TutorialData.lessons[_activeTutorialIndex.value]
        val userPattern = _tutorialInputPattern.value
        val isPassed = currentLesson.validate(userPattern, currentLesson.sampleText)

        if (isPassed) {
            viewModelScope.launch {
                repository.markLessonCompleted(currentLesson.id, userPattern)
            }
        }
    }
}
