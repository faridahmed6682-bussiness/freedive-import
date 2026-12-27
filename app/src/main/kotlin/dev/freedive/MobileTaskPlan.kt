package dev.freedive

internal const val DEFAULT_MAX_PLAN_STEPS = 12
private const val MAX_GOAL_CLAUSE_CHARS = 180

internal enum class MobileStepKind {
    OPEN_APP, SEARCH, NAVIGATE, TAP, INPUT_TEXT, VERIFY, CONFIRM_SENSITIVE
}

internal enum class StepState {
    PENDING, ACTIVE, DONE, SKIPPED, FAILED
}

internal data class MobilePlanStep(
    val index: Int,
    val kind: MobileStepKind,
    val summary: String,
    val requiresApproval: Boolean = false,
    val state: StepState = StepState.PENDING
)

// On-device Sequential Thinking breakdown for long or multi-step mobile tasks.
internal data class MobileTaskPlan(
    val goal: String,
    val steps: List<MobilePlanStep>,
    val matchedSkills: List<String> = emptyList(),
    val maxSteps: Int = DEFAULT_MAX_PLAN_STEPS
) {
    val nextPendingStep: MobilePlanStep?
        get() = steps.firstOrNull { it.state == StepState.PENDING || it.state == StepState.ACTIVE }

    val isComplete: Boolean
        get() = steps.all { it.state == StepState.DONE || it.state == StepState.SKIPPED }

    fun advance(stepIndex: Int, newState: StepState): MobileTaskPlan {
        if (stepIndex !in steps.indices) return this
        val updated = steps.mapIndexed { idx, step ->
            if (idx == stepIndex) step.copy(state = newState) else step
        }
        return copy(steps = updated)
    }

    fun progressSummary(): String {
        val done = steps.count { it.state == StepState.DONE || it.state == StepState.SKIPPED }
        val next = nextPendingStep?.summary
        return if (next == null) "$done/${steps.size} done" else "$done/${steps.size} done · next: $next"
    }
}

private val clauseSplitRegex = Regex(
    """(?:\s*,\s*|\s*;\s*|\s+(?:and then|then|after that|and)\s+|\s+(?:এবং|তারপর|এরপর|ও|আর)\s+)""",
    RegexOption.IGNORE_CASE
)

private val sensitiveActionRegex = Regex(
    """(?<![\p{L}\p{N}\p{M}])(?:pay|payment|send|transfer|delete|remove|uninstall|purchase|buy|order|""" +
        """reset|পেমেন্ট|টাকা|পাঠাও|পাঠিয়ে|পাঠিয়ে|ট্রান্সফার|ডিলিট|মুছে|আনইনস্টল|কেনা|অর্ডার|রিসেট)(?![\p{L}\p{N}\p{M}])""",
    RegexOption.IGNORE_CASE
)

private val openRegex = Regex(
    """(?<![\p{L}\p{N}\p{M}])(?:open|launch|start|go to|খোলো|খুলে|চালু|ওপেন)(?![\p{L}\p{N}\p{M}])""",
    RegexOption.IGNORE_CASE
)

private val searchRegex = Regex(
    """(?<![\p{L}\p{N}\p{M}])(?:search|find|look up|সার্চ|খোঁজ|খুজ|খুঁজ)(?![\p{L}\p{N}\p{M}])""",
    RegexOption.IGNORE_CASE
)

private val inputRegex = Regex(
    """(?<![\p{L}\p{N}\p{M}])(?:type|enter|write|fill|লিখো|লিখে|টাইপ)(?![\p{L}\p{N}\p{M}])""",
    RegexOption.IGNORE_CASE
)

private val tapRegex = Regex(
    """(?<![\p{L}\p{N}\p{M}])(?:tap|click|press|select|toggle|turn on|turn off|enable|disable|play|""" +
        """ট্যাপ|ক্লিক|চাপো|চালান|বন্ধ|প্লে)(?![\p{L}\p{N}\p{M}])""",
    RegexOption.IGNORE_CASE
)

private fun classifyMobileClause(clause: String): Pair<MobileStepKind, Boolean> {
    if (sensitiveActionRegex.containsMatchIn(clause)) {
        return MobileStepKind.CONFIRM_SENSITIVE to true
    }
    val kind = when {
        searchRegex.containsMatchIn(clause) -> MobileStepKind.SEARCH
        inputRegex.containsMatchIn(clause) -> MobileStepKind.INPUT_TEXT
        openRegex.containsMatchIn(clause) -> MobileStepKind.OPEN_APP
        tapRegex.containsMatchIn(clause) -> MobileStepKind.TAP
        else -> MobileStepKind.NAVIGATE
    }
    return kind to false
}

internal fun buildMobileTaskPlan(
    goal: String,
    matchedSkills: List<String> = emptyList(),
    maxSteps: Int = DEFAULT_MAX_PLAN_STEPS
): MobileTaskPlan {
    val cleanGoal = goal.trim().take(MAX_GOAL)
    val budget = maxSteps.coerceIn(2, DEFAULT_MAX_PLAN_STEPS)
    if (cleanGoal.isEmpty()) {
        return MobileTaskPlan("", emptyList(), matchedSkills.take(5), budget)
    }
    val rawClauses = cleanGoal.split(clauseSplitRegex)
        .map { it.trim().take(MAX_GOAL_CLAUSE_CHARS) }
        .filter { it.isNotEmpty() }
        .take(budget - 1)
    val steps = mutableListOf<MobilePlanStep>()
    for ((idx, clause) in rawClauses.withIndex()) {
        val (kind, approval) = classifyMobileClause(clause)
        steps += MobilePlanStep(
            index = idx,
            kind = kind,
            summary = clause,
            requiresApproval = approval,
            state = if (idx == 0) StepState.ACTIVE else StepState.PENDING
        )
    }
    steps += MobilePlanStep(
        index = steps.size,
        kind = MobileStepKind.VERIFY,
        summary = "Verify the screen matches the goal",
        requiresApproval = false,
        state = StepState.PENDING
    )
    return MobileTaskPlan(cleanGoal, steps, matchedSkills.take(5), budget)
}
