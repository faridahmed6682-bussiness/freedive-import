package dev.freedive

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class ControlActivity : Activity() {
    private lateinit var toggle: Button
    private lateinit var setup: Button
    private lateinit var summary: Button
    private lateinit var goal: EditText
    private lateinit var status: TextView
    private lateinit var ask: ImageButton
    private lateinit var review: Button
    private lateinit var stop: ImageButton
    private val worker = Executors.newSingleThreadExecutor()
    private var pending: (() -> Unit)? = null
    private var pendingLaunch: (() -> Unit)? = null
    private var githubApprovalDialog: AlertDialog? = null
    private var gmailApprovalDialog: AlertDialog? = null
    private val gmailSendClient = GmailSendClient()
    private var listenWhenFocused = false
    private lateinit var home: ChatHome
    private val chatSettings by lazy { getSharedPreferences("freedive.chat", MODE_PRIVATE) }
    private val githubClient = GitHubSyncClient()
    private val voice by lazy { LocalVoice(this) }
    private var dark = false
    private val mode get() = when {
        chatSettings.getBoolean("chatOnly", false) -> ChatMode.TEXT
        pipWorkspace == PipWorkspace.BACKGROUND -> ChatMode.BACKGROUND
        else -> ChatMode.WATCH
    }
    private val updateChat: () -> Unit = {
        home.render()
        refresh()
    }
    private val launch = Runnable {
        if (!review.isVisible && (!quickNavigation || !status.fullyReadable())) {
            review.isVisible = pendingLaunch != null
            return@Runnable
        }
        val action = pendingLaunch
        cancel(null)
        action?.invoke()
    }

    override fun onCreate(state: Bundle?) {
        applyPipTheme()
        super.onCreate(state)
        if (showPipSetup()) return
        SavedModelStore.restoreIfNeeded(this)?.let { ApiKeyHealthChecker.checkIfNeeded(it) }
        dark = pipDark
        preparePipWindow()
        ChatTasks.connect(this)
        home = ChatHome(this, ::changeMode, ::openChat, ::stopTask, ::openChatRepoDialog)
        with(ControlViews(this)) {
            toggle = button(R.string.pip_setup, R.id.control_toggle, surface).apply {
                minHeight = dp(48)
                textSize = 15f
                setTextColor(mint)
                setPadding(dp(22), dp(10), dp(22), dp(10))
                compoundDrawablePadding = dp(8)
                background = ripple(surface, 26)
                setOnClickListener {
                    when {
                        mode != ChatMode.TEXT -> togglePip()
                        ModelSession.current == null -> chooseModel()
                        else -> openChat(null, !ChatTasks.privateMode)
                    }
                }
            }
            summary = button(R.string.pip_setup_hint, R.id.control_model_status, ink).apply {
                typeface = font
                textSize = 13f
                setTextColor(muted)
                setOnClickListener {
                    if ((mode == ChatMode.TEXT || ControlService.connected == null) && ModelSession.current == null)
                        chooseModel() else settings()
                }
            }
            review = button(R.string.confirm, R.id.model_review, mint).apply {
                visibility = View.GONE
                setOnClickListener { launch.run() }
            }
            status = label(size = 15, color = primaryText).apply {
                id = R.id.model_status
                gravity = Gravity.CENTER
                visibility = View.GONE
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                doAfterTextChanged {
                    isVisible = !it.isNullOrEmpty()
                    if (isVisible) home.follow()
                }
            }
            val composer = composer()
            setContentView(home.layout(setup, toggle, summary, composer, status, review))
        }
    }

    private fun ControlViews.composer(): LinearLayout {
        goal = field(mode.prompt, R.id.model_prompt).apply {
            textSize = 16f
            background = null
            setPadding(dp(10), dp(10), dp(6), dp(10))
            isSingleLine = false
            maxLines = if (config.screenHeightDp < 520) 2 else 5
            imeOptions = (imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEND) {
                    if (ask.isEnabled && ask.isVisible) submit()
                    true
                } else false
            }
            onEdit { cancel(null) }
        }
        setup = button(R.string.control_model_setup, R.id.control_model, ink).apply {
            setTextColor(primaryText)
            textSize = if (compact) 15f else 16f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, icon(R.drawable.model_expand, muted), null)
            setOnClickListener { chooseModel() }
        }
        ask = iconButton(R.drawable.pip_send, R.string.pip_submit, mint, if (dark) ink else Color.WHITE).apply {
            id = R.id.model_ask
            setOnClickListener { submit() }
        }
        stop = iconButton(R.drawable.pip_stop, R.string.stop, rose, Color.WHITE).apply {
            id = R.id.model_stop
            visibility = View.GONE
            setOnClickListener { stopTask() }
        }
        updateActions()
        return LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(6), dp(4))
            background = shape(card, 30).apply { setStroke(dp(1), stroke) }
            elevation = dp(3).toFloat()
            outlineAmbientShadowColor = mint
            outlineSpotShadowColor = muted
            addView(goal, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(iconButton(R.drawable.pip_mic, R.string.pip_mic, card).apply {
                id = R.id.pip_mic
                setOnClickListener { listen() }
            })
            addView(ask)
            addView(stop)
        }
    }

    private fun stopTask() {
        if (voice.isListening) voice.cancel()
        if (ChatTasks.active) {
            ControlService.connected?.collapse()
            ChatTasks.cancel()
        } else cancel(R.string.model_cancelled)
    }

    private fun openChat(id: String?, temporary: Boolean) {
        if (ChatTasks.active) {
            status.setText(R.string.chat_task_interrupt)
            return
        }
        cancel(null)
        goal.text.clear()
        hideKeyboard()
        ChatTasks.select(id, temporary)
        home.follow()
    }

    private fun changeMode(next: ChatMode) {
        if (ChatTasks.active) return
        cancel(null)
        if (next == ChatMode.BACKGROUND) {
            choosePipDisplay { selection ->
                if (selection != null) chatSettings.edit { putBoolean("chatOnly", false) }
                refresh()
            }
        } else {
            chatSettings.edit { putBoolean("chatOnly", next == ChatMode.TEXT) }
            if (next == ChatMode.WATCH) {
                ControlService.connected?.takeIf { it.background != null }?.collapse()
                pipWorkspace = PipWorkspace.SCREEN
            }
            refresh()
        }
    }

    private fun chooseModel() = startActivity(Intent(this, ModelSettings::class.java))

    private fun settings() = startActivity(Intent(this, PipSettings::class.java))

    private fun togglePip() {
        val service = ControlService.connected ?: return accessSettings()
        cancel(null)
        if (service.showing) {
            service.hide()
            refresh()
        } else if (service.showHandle()) {
            moveTaskToBack(true)
        } else status.setText(R.string.control_unavailable)
    }

    private fun refresh() {
        val service = ControlService.connected
        val session = ModelSession.current
        val chat = mode == ChatMode.TEXT
        toggle.setText(when {
            chat && session == null -> R.string.chat_ask_model
            chat && ChatTasks.privateMode -> R.string.chat_new
            chat -> R.string.chat_private
            service == null -> R.string.pip_setup
            service.showing -> R.string.control_hide
            else -> R.string.control_show
        })
        val icon = when {
            chat && session == null -> R.drawable.pip_model
            chat && ChatTasks.privateMode -> R.drawable.chat_new
            chat -> R.drawable.chat_private
            service == null -> R.drawable.pip_access
            else -> R.drawable.chat_star
        }
        toggle.setCompoundDrawablesRelativeWithIntrinsicBounds(
            ContextCompat.getDrawable(this, icon)?.mutate()?.apply { setTint(toggle.currentTextColor) }, null, null, null)
        setup.text = when {
            session == null && chat -> getText(R.string.control_name)
            session == null && (resources.configuration.screenWidthDp < 380 || resources.configuration.fontScale > 1.25f) ->
                getText(R.string.pip_model)
            session == null -> getText(R.string.chat_ask_model)
            session.config.phone -> getText(R.string.provider_phone)
            else -> session.config.model
        }
        val sharing = when {
            service == null -> when {
                session == null -> R.string.pip_setup_hint
                session.config.phone -> R.string.model_on_phone
                else -> R.string.pip_no_access
            }
            session == null -> R.string.pip_manual
            agentVision -> R.string.pip_vision_mode
            agentScreenAccess -> R.string.pip_text_mode
            else -> R.string.pip_agent_off
        }
        val live = when {
            service == null -> null
            session != null && !session.config.isRealtime && followUpVoiceEnabled -> when {
                agentVision -> R.string.pip_hands_free_images
                agentScreenAccess -> R.string.pip_hands_free_text
                else -> R.string.pip_hands_free_goal
            }
            earlyPlanning && agentVision -> R.string.pip_early_vision_mode
            earlyPlanning -> R.string.pip_early_text_mode
            !agentLive -> null
            agentVision -> R.string.pip_live_vision_mode
            else -> R.string.pip_live_text_mode
        }
        summary.setText(when {
            !chat -> live ?: sharing
            session == null -> R.string.pip_setup_hint
            session.config.phone -> R.string.model_on_phone
            else -> R.string.chat_mode_hint
        })
        if (ChatTasks.privateMode) summary.text = getString(R.string.chat_private_badge, summary.text)
        goal.setHint(mode.prompt)
        home.refresh(mode)
        updateActions()
        ask.stateDescription = if (session != null) summary.text else null
        findViewById<View>(R.id.pip_mic).apply {
            contentDescription = getString(if (chat) R.string.chat_voice else R.string.pip_mic)
            stateDescription = if (!chat && live != null) summary.text else null
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(goal.windowToken, 0)
    }

    private fun listen() {
        if (!hasWindowFocus()) return
        hideKeyboard()
        listenWhenFocused = false
        cancel(null)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        } else if (mode == ChatMode.TEXT || ChatTasks.active && mode == ChatMode.BACKGROUND) {
            if (!voice.isAvailable()) return cancel(R.string.voice_absent)
            voice.language = VoicePreference.language
            status.setText(R.string.voice_listening)
            voice.start({ status.text = it }, {
                goal.setText(it)
                goal.setSelection(goal.length())
                updateActions()
            }, {
                status.text = it
                updateActions()
            })
            updateActions()
        } else {
            val service = ControlService.connected ?: return accessSettings()
            if (service.startListening()) moveTaskToBack(true)
            else status.setText(R.string.control_unavailable)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != MICROPHONE) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            listenWhenFocused = true
            if (hasWindowFocus()) listen()
        } else status.setText(if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))
            R.string.microphone_denied else R.string.pip_mic_off)
    }

    private fun submit() {
        if (!hasWindowFocus()) return
        val text = message()
        if (text.isBlank() || text.length > MAX_GOAL || goal.text.hasAmbiguousFormatting()) {
            return cancel(R.string.model_invalid)
        }
        hideKeyboard()
        val service = ControlService.connected
        if (mode == ChatMode.TEXT || service == null && mode == ChatMode.WATCH) {
            if (ModelSession.current != null) requestPlan() else chooseModel()
            return
        }
        cancel(null)
        if (service == null) return accessSettings()
        if (ChatTasks.active && parseCommand(text.trim()) == Command.Stop) {
            goal.text.clear()
            return stopTask()
        }
        if (mode == ChatMode.BACKGROUND && ModelSession.current == null) return chooseModel()
        if (service.startGoal(text, service.replacementContext())) {
            goal.clearFocus()
            goal.text.clear()
            if (mode == ChatMode.WATCH) moveTaskToBack(true)
        } else status.setText(R.string.control_unavailable)
    }

    private fun message() = goal.text.toString().replace("\r\n", " ").replace('\n', ' ')

    private companion object {
        const val MICROPHONE = 1
        const val GMAIL_SEND_AUTH_REQUEST_CODE = 4108
        const val MAX_GMAIL_SENDS_PER_SESSION = 5
        // Process-level so activity recreation during the Play Services
        // consent resolution cannot silently drop an approved send.
        var pendingGmailSend: Triple<String, AgentAction.EmailSend, String>? = null
        var gmailSendCount = 0
    }

    override fun onStart() {
        super.onStart()
        if (::status.isInitialized) ControlService.connected?.chatVisible = true
    }

    override fun onStop() {
        if (::status.isInitialized) ControlService.connected?.chatVisible = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (!::status.isInitialized) return
        if (dark != pipDark) return recreate()
        ChatTasks.observe(updateChat)
        updateChat()
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!::status.isInitialized) return
        if (focused) {
            refresh()
            if (listenWhenFocused) listen()
        } else if (pending != null || pendingLaunch != null) cancel(R.string.model_cancelled)
    }

    override fun onPause() {
        listenWhenFocused = false
        if (::status.isInitialized) {
            ChatTasks.remove(updateChat)
            home.pause()
            cancel(null)
        }
        super.onPause()
    }

    override fun onDestroy() {
        githubApprovalDialog?.dismiss()
        githubApprovalDialog = null
        gmailApprovalDialog?.dismiss()
        gmailApprovalDialog = null
        if (::home.isInitialized) home.dispose()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun cancel(reason: Int?) {
        githubApprovalDialog?.dismiss()
        githubApprovalDialog = null
        gmailApprovalDialog?.dismiss()
        gmailApprovalDialog = null
        // pendingGmailSend survives pause/recreation: the consent sheet
        // itself pauses this activity, and the approved send must not
        // be silently dropped. It is cleared on result/failure.
        if (voice.isListening) voice.cancel()
        if (pending != null || pendingLaunch != null) home.render()
        pending?.invoke()
        pending = null
        pendingLaunch = null
        status.removeCallbacks(launch)
        status.removeCallbacks(expire)
        updateActions()
        review.visibility = View.GONE
        status.text = reason?.let { getString(it) }.orEmpty()
    }

    private val expire = Runnable { cancel(R.string.preview_expired) }

    private fun updateActions() {
        ask.isEnabled = pending == null && !goal.text.isNullOrBlank()
        ask.alpha = if (ask.isEnabled) 1f else 0.45f
        val redirect = ChatTasks.active && mode != ChatMode.TEXT
        ask.isVisible = pending == null && pendingLaunch == null && !voice.isListening &&
            (!ChatTasks.active || redirect && ask.isEnabled)
        ask.contentDescription = getString(if (redirect) R.string.pip_redirect else R.string.pip_submit)
        stop.isVisible = !ask.isVisible || ChatTasks.active
    }

    private fun requestPlan() {
        val session = ModelSession.current ?: return
        cancel(null)
        if (!hasWindowFocus() || goal.text.hasAmbiguousFormatting()) return cancel(R.string.model_invalid)
        val text = message()
        if (parseCommand(text) == Command.Stop) return cancel(R.string.stopped)
        if (!text.isVisibleValue(MAX_GOAL)) return cancel(R.string.model_invalid)
        if (!standaloneMessage(text)) return cancel(R.string.model_refused)
        if (mode != ChatMode.TEXT && text.asksAboutScreen()) return cancel(R.string.agent_ask_over_app)
        val chat = mode == ChatMode.TEXT
        val boundRepo = if (chat) ChatTasks.currentRepo() else null
        val baseTurn = AgentTurn(
            text, null, emptyList(), emptyList(),
            standalone = true,
            chatOnly = chat,
            previous = if (chat) ChatTasks.chatContext() else null,
            boundRepo = boundRepo
        )
        val stopRequest: () -> Unit
        val request: (AgentTurn) -> PlannerResult
        if (session.config.isRealtime) {
            if (!session.config.isValid) return cancel(R.string.model_invalid)
            val channel = session.connectRealtime()
            stopRequest = channel::close
            request = { activeTurn -> channel.use { it.next(activeTurn) } }
        } else {
            val client = session.newRequest()
            stopRequest = client::cancel
            request = { activeTurn -> client.next(activeTurn) }
        }
        val appCtx = applicationContext
        val remoteMcp = if (chat) RemoteMcpClient(
            pairingHeader = {
                runCatching { ensureFreePairing(appCtx).headerValue() }.getOrNull()
            }
        ) else null
        pending = stopRequest
        home.render(text)
        updateActions()
        status.text = getString(R.string.model_pending, session.config.model)
        try {
            worker.execute {
                if (ModelSession.current !== session || stopRequest !== pending) {
                    stopRequest()
                    return@execute
                }
            val turn = if (chat) {
                val mcpCache = McpSessionStore.ensureCache(McpOnDemandCache.get(appCtx))
                val mcpCtx = McpChatContextRunner.collectForChat(
                    goal = text,
                    backend = AndroidMobileMcpBackend(appCtx),
                    skillLookup = { goalText ->
                        if (BundledSkills.enabled(appCtx)) BundledSkills.search(appCtx, goalText, limit = 3)
                        else emptyList()
                    },
                    remoteClient = remoteMcp,
                    cache = mcpCache,
                    boundRepo = boundRepo,
                    githubClient = if (boundRepo != null) githubClient else null
                )
                if (ModelSession.current !== session || stopRequest !== pending) {
                    stopRequest()
                    return@execute
                }
                baseTurn.copy(mcpContext = mcpCtx)
            } else baseTurn
            val result = request(turn)
            runOnUiThread {
                if (isFinishing || isDestroyed || stopRequest !== pending) return@runOnUiThread
                pending = null
                if (!hasWindowFocus() || ModelSession.current !== session || message() != text) {
                    return@runOnUiThread cancel(R.string.model_cancelled)
                }
                if (mode == ChatMode.TEXT && chat && result.problem() == null) {
                    val reply = result.action
                    when {
                        reply is AgentAction.Answer && isValidChatAnswer(reply) -> {
                            goal.text.clear()
                            if (!ChatTasks.chat(text, reply.text)) status.text = reply.text
                        }
                        reply is AgentAction.GitHubWrite -> {
                            val currentBinding = ChatTasks.currentRepo()
                            val rejectReason = validateGitHubProposalForChat(reply, currentBinding)
                            if (rejectReason != null || !McpSessionStore.github.connected || currentBinding == null) {
                                updateActions()
                                status.text = getString(R.string.mcp_github_action_refused, rejectReason ?: "github_disconnected")
                            } else {
                                updateActions()
                                confirmGitHubWrite(text, reply, currentBinding, ChatTasks.currentId)
                            }
                        }
                        reply is AgentAction.EmailSend -> {
                            val google = McpSessionStore.connector(McpConnectorPreset.GOOGLE_WORKSPACE)
                            val rejectReason = validateGmailSendProposal(reply, text)
                            if (rejectReason != null || google?.connected != true || google.token.isBlank()) {
                                updateActions()
                                status.text = getString(
                                    R.string.mcp_gmail_action_refused,
                                    rejectReason ?: "google_not_connected"
                                )
                            } else {
                                updateActions()
                                confirmGmailSend(text, reply, ChatTasks.currentId)
                            }
                        }
                        else -> {
                            updateActions()
                            status.setText(R.string.chat_hint_action)
                        }
                    }
                } else if (chat == (mode == ChatMode.TEXT)) {
                    showReply(text, session, result)
                } else cancel(R.string.model_cancelled)
            }
        }
        } catch (_: RejectedExecutionException) {
            pending = null
            stopRequest()
        }
    }

    private fun openChatRepoDialog() {
        val gh = McpSessionStore.github
        val bound = ChatTasks.currentRepo()
        val options = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (gh.connected && gh.accessibleRepos.isNotEmpty()) {
            for (repo in gh.accessibleRepos.take(25)) {
                val mark = if (bound?.allowsRepo(repo) == true) "● " else ""
                options.add("$mark$repo")
                actions.add {
                    val branch = if (repo.equals(gh.ownerRepo, true) && isValidGitHubBranch(gh.branch)) gh.branch else "main"
                    ChatTasks.bindRepo(ChatRepoBinding(repo, branch))
                    refresh()
                }
            }
        } else if (isValidGitHubRepo(gh.ownerRepo)) {
            options.add(gh.ownerRepo)
            actions.add {
                ChatTasks.bindRepo(ChatRepoBinding(gh.ownerRepo, gh.branch))
                refresh()
            }
        }
        if (bound != null) {
            options.add(getString(R.string.mcp_github_chat_unbind))
            actions.add {
                ChatTasks.unbindRepo()
                refresh()
            }
        }
        options.add(getString(R.string.mcp_github_chat_open_hub))
        actions.add { startActivity(Intent(this, McpHubActivity::class.java)) }
        AlertDialog.Builder(this)
            .setTitle(R.string.mcp_github_repo_label)
            .setItems(options.toTypedArray()) { _, idx -> actions[idx]() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmGitHubWrite(
        question: String,
        proposal: AgentAction.GitHubWrite,
        binding: ChatRepoBinding,
        capturedChatId: String
    ) {
        val titleRes = if (proposal.delete) R.string.mcp_github_delete_title else R.string.mcp_github_push_title
        val positiveRes = if (proposal.delete) R.string.mcp_github_approve_delete else R.string.mcp_github_approve_push
        val message = if (proposal.delete) {
            getString(R.string.mcp_github_delete_confirm, binding.ownerRepo, binding.branch, proposal.path, proposal.message)
        } else {
            val preview = proposal.content.orEmpty().take(500).let {
                if ((proposal.content?.length ?: 0) > 500) "$it…" else it
            }
            getString(R.string.mcp_github_push_confirm, binding.ownerRepo, binding.branch, proposal.path, proposal.message, preview)
        }
        githubApprovalDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                status.setText(R.string.model_cancelled)
            }
            .setPositiveButton(positiveRes) { _, _ ->
                val gh = McpSessionStore.github
                val currentBinding = ChatTasks.currentRepo()
                if (!gh.connected || gh.token.isBlank() || ChatTasks.currentId != capturedChatId || currentBinding != binding) {
                    status.text = getString(R.string.mcp_github_action_refused, "scope_changed")
                    return@setPositiveButton
                }
                val reject = validateGitHubProposalForChat(proposal, currentBinding)
                if (reject != null) {
                    status.text = getString(R.string.mcp_github_action_refused, reject)
                    return@setPositiveButton
                }
                val token = gh.token
                goal.text.clear()
                status.setText(R.string.mcp_github_action_working)
                try {
                worker.execute {
                    val outcome = if (proposal.delete) {
                        githubClient.deleteFile(token, binding.ownerRepo, binding.branch, proposal.path, proposal.message)
                    } else {
                        githubClient.pushFile(
                            token, binding.ownerRepo, binding.branch, proposal.path,
                            proposal.content.orEmpty(), proposal.message
                        )
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val textReply = when (outcome) {
                            is GitHubWriteResult.Ok -> {
                                val shaPart = if (outcome.commitSha.isNotBlank()) " · ${outcome.commitSha}" else ""
                                McpSessionStore.approvalQueue.recordActivity(
                                    if (outcome.deleted) "github_delete" else "github_push",
                                    "${binding.ownerRepo}:${outcome.path}$shaPart"
                                )
                                getString(
                                    if (outcome.deleted) R.string.mcp_github_delete_done else R.string.mcp_github_push_done,
                                    outcome.path, binding.ownerRepo, binding.branch, shaPart
                                )
                            }
                            is GitHubWriteResult.Error -> {
                                McpSessionStore.approvalQueue.recordActivity(
                                    if (proposal.delete) "github_delete_err" else "github_push_err",
                                    "${binding.ownerRepo}:${outcome.reason}"
                                )
                                getString(R.string.mcp_github_action_failed, outcome.reason)
                            }
                        }
                        status.text = ""
                        if (ChatTasks.currentId == capturedChatId) {
                            if (!ChatTasks.chat(question, textReply)) status.text = textReply
                        } else {
                            Toast.makeText(this@ControlActivity, textReply, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                } catch (_: RejectedExecutionException) {
                    status.setText(R.string.model_cancelled)
                }
            }
            .create()
        dialog.setOnDismissListener { if (githubApprovalDialog === dialog) githubApprovalDialog = null }
        githubApprovalDialog = dialog
        dialog.show()
    }

    // Email is sent ONLY from this dialog's positive button, after the user
    // sees the exact recipient, subject and full body. Cancel sends nothing.
    private fun confirmGmailSend(
        question: String,
        proposal: AgentAction.EmailSend,
        capturedChatId: String
    ) {
        val message = getString(
            R.string.mcp_gmail_send_confirm,
            proposal.to, proposal.subject, proposal.body
        )
        gmailApprovalDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.mcp_gmail_send_title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                status.setText(R.string.model_cancelled)
            }
            .setPositiveButton(R.string.mcp_gmail_approve_send) { _, _ ->
                val google = McpSessionStore.connector(McpConnectorPreset.GOOGLE_WORKSPACE)
                if (google?.connected != true || ChatTasks.currentId != capturedChatId) {
                    status.text = getString(R.string.mcp_gmail_action_refused, "scope_changed")
                    return@setPositiveButton
                }
                if (gmailSendCount >= MAX_GMAIL_SENDS_PER_SESSION) {
                    status.text = getString(R.string.mcp_gmail_action_refused, "session_limit")
                    return@setPositiveButton
                }
                val reject = validateGmailSendProposal(proposal, question)
                if (reject != null) {
                    status.text = getString(R.string.mcp_gmail_action_refused, reject)
                    return@setPositiveButton
                }
                goal.text.clear()
                status.setText(R.string.mcp_gmail_action_working)
                authorizeGmailSend(question, proposal, capturedChatId)
            }
            .create()
        dialog.setOnDismissListener { if (gmailApprovalDialog === dialog) gmailApprovalDialog = null }
        gmailApprovalDialog = dialog
        dialog.show()
    }

    // Just-in-time gmail.send authorization: requested only after approval,
    // used once, never stored. The Hub search token stays read-only.
    private fun authorizeGmailSend(
        question: String,
        proposal: AgentAction.EmailSend,
        capturedChatId: String
    ) {
        pendingGmailSend = Triple(question, proposal, capturedChatId)
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(GOOGLE_SEND_SCOPE)))
            .build()
        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { result ->
                if (isFinishing || isDestroyed) {
                    pendingGmailSend = null
                    return@addOnSuccessListener
                }
                val pendingIntent = result.pendingIntent
                if (result.hasResolution() && pendingIntent != null) {
                    try {
                        startIntentSenderForResult(
                            pendingIntent.intentSender, GMAIL_SEND_AUTH_REQUEST_CODE,
                            null, 0, 0, 0
                        )
                    } catch (_: Exception) {
                        gmailSendAuthFailed()
                    }
                } else {
                    val granted = result.grantedScopes.any { it == GOOGLE_SEND_SCOPE }
                    val token = result.accessToken.orEmpty()
                    if (granted && token.isNotBlank()) executeGmailSend(token)
                    else gmailSendAuthFailed()
                }
            }
            .addOnFailureListener {
                if (isFinishing || isDestroyed) {
                    pendingGmailSend = null
                    return@addOnFailureListener
                }
                gmailSendAuthFailed()
            }
    }

    @Deprecated("Activity result for Gmail send authorization resolution")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != GMAIL_SEND_AUTH_REQUEST_CODE || !::status.isInitialized) return
        val result = try {
            Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
        } catch (_: Exception) {
            null
        }
        val granted = result?.grantedScopes?.any { it == GOOGLE_SEND_SCOPE } == true
        val token = result?.accessToken.orEmpty()
        if (granted && token.isNotBlank()) executeGmailSend(token) else gmailSendAuthFailed()
    }

    private fun gmailSendAuthFailed() {
        pendingGmailSend = null
        if (!::status.isInitialized || isFinishing || isDestroyed) return
        status.text = getString(R.string.mcp_gmail_action_refused, "send_permission_not_granted")
    }

    private fun executeGmailSend(token: String) {
        val pending = pendingGmailSend ?: return
        pendingGmailSend = null
        val (question, proposal, capturedChatId) = pending
        val googleConnected = McpSessionStore.connector(McpConnectorPreset.GOOGLE_WORKSPACE)?.connected == true
        if (!googleConnected || ChatTasks.currentId != capturedChatId ||
            validateGmailSendProposal(proposal, question) != null
        ) {
            status.text = getString(R.string.mcp_gmail_action_refused, "scope_changed")
            return
        }
        gmailSendCount++
        val sendTask = Runnable {
            // Single attempt, no auto-retry: a timeout must not double-send.
            val outcome = gmailSendClient.send(token, proposal)
            when (outcome) {
                is GmailSendResult.Ok -> McpSessionStore.approvalQueue.recordActivity(
                    "gmail_send", "Sent to @${proposal.to.substringAfter('@')}"
                )
                is GmailSendResult.Error -> McpSessionStore.approvalQueue.recordActivity(
                    "gmail_send_err", outcome.reason
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val textReply = when (outcome) {
                    is GmailSendResult.Ok ->
                        getString(R.string.mcp_gmail_send_done, proposal.to)
                    is GmailSendResult.Error ->
                        getString(R.string.mcp_gmail_action_failed, outcome.reason)
                }
                status.text = ""
                if (ChatTasks.currentId == capturedChatId) {
                    if (!ChatTasks.chat(question, textReply)) status.text = textReply
                } else {
                    Toast.makeText(this@ControlActivity, textReply, Toast.LENGTH_LONG).show()
                }
            }
        }
        // The user already approved: run even if this activity instance is
        // being recreated (worker may already be shut down).
        try {
            worker.execute(sendTask)
        } catch (_: Exception) {
            Thread(sendTask, "gmail-send").start()
        }
    }

    // Only a named, built-in destination can be offered without screen controls.
    private fun AgentAction.Open.destination(text: String): Destination? {
        if (target != null) return null
        return Destination.entries.singleOrNull { page ->
            val labels = listOf(page.title, page.chineseName) + page.aliases
            (page.name.equals(app, true) || labels.any { it.equals(app, true) }) &&
                (labels.any(text::mentions) || text.contains(page.chineseName))
        }
    }

    private fun showReply(text: String, session: ModelSession, result: PlannerResult) {
        updateActions()
        val action = result.action
        val problem = result.problem()
        val cost = session.usage(this, result.usage)
        if (problem != null) {
            status.text = getString(R.string.model_with_cost, getString(problem), cost)
            return
        }
        val search = (action as? AgentAction.Search)?.request
        val destination = when (action) {
            is AgentAction.Open -> action.destination(text)
            is AgentAction.Search -> search
            else -> null
        }
        val permission = destination?.handoffDecision(text)
        if (destination == null || permission == Decision.MANUAL) {
            status.text = when {
                action is AgentAction.Answer && isValidAnswer(action, null) -> action.text
                action == AgentAction.Inspect -> getString(R.string.agent_ask_over_app)
                action is AgentAction.Blocked -> getString(action.reason?.message ?: R.string.agent_declined)
                else -> getString(R.string.model_with_cost, getString(R.string.model_format), cost)
            }
            return
        }
        val name = destination.displayName(this)
        val preview = if (destination is WebSearch) getString(R.string.web_search, name, destination.query)
            else getString(R.string.handoff_question, name)
        status.text = getString(R.string.model_with_cost, preview, cost)
        val shown = SystemClock.elapsedRealtime()
        pendingLaunch = {
            if (hasWindowFocus() && ModelSession.current === session && text == message() &&
                !goal.text.hasAmbiguousFormatting() &&
                SystemClock.elapsedRealtime() - shown in 0 until Session.LIFETIME_MS) {
                try {
                    startActivity(destination.intent(this))
                    status.setText(R.string.handoff_result)
                } catch (_: ActivityNotFoundException) {
                    status.text = getString(R.string.handoff_unavailable, name)
                } catch (_: SecurityException) {
                    status.setText(R.string.handoff_blocked)
                }
            } else cancel(R.string.preview_expired)
        }
        updateActions()
        review.text = getString(R.string.model_open, name)
        status.postDelayed(expire, Session.LIFETIME_MS)
        if (permission == Decision.DIRECT && quickNavigation) {
            val proposal = pendingLaunch
            status.doOnPreDraw {
                if (pendingLaunch !== proposal) return@doOnPreDraw
                val delay = searchPreviewTime(SystemClock.elapsedRealtime() - shown)
                if (delay == null || !status.fullyReadable()) review.isVisible = true
                else status.postDelayed(launch, delay)
            }
        } else {
            review.visibility = View.VISIBLE
        }
    }
}
