package dev.freedive

/**
 * Deterministic, zero-LLM screen transition analyzer comparing before/after
 * accessibility snapshots. Helps detect stalled taps, unexpected app switches
 * (action-rebinding signals), and sudden modal/permission popups quickly on
 * low-RAM devices.
 */
internal enum class TransitionKind {
    UNCHANGED,
    STALLED_LOOP,
    APP_SWITCHED,
    MODAL_APPEARED,
    PROGRESSED
}

internal data class ReflectionResult(
    val kind: TransitionKind,
    val afterFingerprint: Long,
    val advice: String
)

internal object ActionReflection {
    private val modalKeywords = Regex(
        """(?<![\p{L}\p{M}\p{N}])(?:allow|deny|permission|grant|confirm|cancel|ok|error|warning|alert|""" +
            """update|install|verify|sign in|log in|otp|pay|send|delete|unsubscribe|block)(?![\p{L}\p{M}\p{N}])|""" +
            """অনুমতি|নিশ্চিত|বাতিল|ত্রুটি|সতর্কতা|允许|取消|确认|错误|权限""",
        RegexOption.IGNORE_CASE
    )

    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L

    fun fingerprint(screen: ControlScreen): Long {
        var hash = FNV_OFFSET
        fun mix(text: String) {
            for (ch in text) {
                hash = (hash xor ch.code.toLong()) * FNV_PRIME
            }
            hash = (hash xor 0x1fL) * FNV_PRIME
        }
        mix(screen.packageName)
        mix(screen.windowId.toString())
        for (target in screen.targets) {
            mix(target.label)
            mix(if (target.checked == true) "1" else if (target.checked == false) "0" else "-")
            mix(if (target.selected) "s" else "-")
        }
        return hash
    }

    /**
     * Analyzes what happened after an action.
     *
     * @param before Screen snapshot captured immediately before dispatch.
     * @param after Screen snapshot captured after dispatch settled.
     * @param recentFingerprints Fingerprints from the last 1–3 steps (most recent last).
     */
    fun analyze(
        before: ControlScreen,
        after: ControlScreen,
        recentFingerprints: List<Long> = emptyList()
    ): ReflectionResult {
        val afterFp = fingerprint(after)
        val beforeFp = fingerprint(before)

        if (after.packageName != before.packageName) {
            return ReflectionResult(
                TransitionKind.APP_SWITCHED,
                afterFp,
                "Foreground app changed unexpectedly; recheck target before acting."
            )
        }

        if (afterFp == beforeFp) {
            val repeatedCount = recentFingerprints.count { it == afterFp }
            return if (repeatedCount >= 1) {
                ReflectionResult(
                    TransitionKind.STALLED_LOOP,
                    afterFp,
                    "Screen remained identical across repeated actions; stop or try another strategy."
                )
            } else {
                ReflectionResult(
                    TransitionKind.UNCHANGED,
                    afterFp,
                    "No visible change after action; control may be disabled, loading, or ignored."
                )
            }
        }

        val windowChanged = after.windowId != before.windowId
        val panelAppeared = after.layer?.panel == true && before.layer?.panel != true
        val modalSignal = after.needsUser || after.targets.any {
            it.clickable && modalKeywords.containsMatchIn(it.label) &&
                before.targets.none { prev -> prev.label.equals(it.label, true) }
        }
        val shrunkSharply = after.targets.size < before.targets.size / 2 && after.targets.isNotEmpty()
        if ((windowChanged || panelAppeared || shrunkSharply) && modalSignal) {
            return ReflectionResult(
                TransitionKind.MODAL_APPEARED,
                afterFp,
                "A dialog or prompt appeared; inspect it carefully and stop for user approval if sensitive."
            )
        }

        return ReflectionResult(
            TransitionKind.PROGRESSED,
            afterFp,
            "Screen updated after action."
        )
    }
}
