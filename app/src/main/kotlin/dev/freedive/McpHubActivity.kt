package dev.freedive

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.net.toUri
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import androidx.core.view.isVisible
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

// Unified MCP Hub matching Freedive's ControlViews color/button system and the pill-tab sync layout.
class McpHubActivity : PipSettingsPage() {
    private companion object {
        const val GOOGLE_AUTH_REQUEST_CODE = 4107
    }

    private enum class Tab { GITHUB, INTEGRATIONS, LOCAL, SKILLS }

    private val ui by lazy { ControlViews(this) }
    private val worker = Executors.newFixedThreadPool(4)
    private val githubClient = GitHubSyncClient()
    private val deviceFlowClient = GitHubDeviceFlowClient()
    private val remoteClient = RemoteMcpClient(
        pairingHeader = {
            runCatching { ensureFreePairing(applicationContext).headerValue() }.getOrNull()
        }
    )
    private var currentTab = Tab.GITHUB
    private var showLocalToken = false
    private var skillQuery = ""
    private var skillResults: List<String> = emptyList()
    private var lastDeviceStatus: String? = null
    private var lastUiSnapshot: String? = null
    private var busy = false
    private var deviceFlowCancel: AtomicBoolean? = null
    private var deviceFlowDialog: AlertDialog? = null
    private val queueListener: () -> Unit = {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) render()
        }
    }

    private fun runAsync(block: () -> Unit): Boolean {
        if (isDestroyed || isFinishing || worker.isShutdown) return false
        return try {
            worker.execute(block)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ChatTasks.connect(this)
        McpSessionStore.ensureCache(McpOnDemandCache.get(this))
        if (handleOAuthCallback(intent)) currentTab = Tab.INTEGRATIONS
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleOAuthCallback(intent)) currentTab = Tab.INTEGRATIONS
        render()
    }

    // Notion OAuth returns via dev.freedive.control:/oauth/notion?code=...&state=...
    // State must match the pending request and be fresh; anything else is
    // ignored so another app cannot inject a code.
    private fun handleOAuthCallback(intent: Intent?): Boolean {
        val data = intent?.data ?: return false
        if (data.scheme != "dev.freedive.control" || !data.host.isNullOrEmpty() || data.path != "/oauth/notion") return false
        val pending = McpOAuthStore.pending ?: return true
        val code = data.getQueryParameter("code").orEmpty()
        val state = data.getQueryParameter("state").orEmpty()
        McpOAuthStore.pending = null
        val stateMatches = MessageDigest.isEqual(
            state.toByteArray(Charsets.UTF_8),
            pending.state.toByteArray(Charsets.UTF_8)
        )
        if (code.isBlank() || !stateMatches || pending.isExpired()) {
            Toast.makeText(this, R.string.mcp_oauth_failed, Toast.LENGTH_LONG).show()
            return true
        }
        Toast.makeText(this, R.string.mcp_testing, Toast.LENGTH_SHORT).show()
        runAsync {
            val tokens = McpOAuthClient().exchangeNotionCode(
                pending.clientId, code, pending.codeVerifier
            )
            val result = tokens?.let { remoteClient.probe(NOTION_MCP_URL, it.accessToken) }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (tokens != null && result?.ok == true && result.toolNames.isNotEmpty()) {
                    McpOAuthStore.putRefresh(McpConnectorPreset.NOTION, tokens.refreshToken)
                    McpSessionStore.ensureCache(McpOnDemandCache.get(this@McpHubActivity))
                        .put("manifest", McpConnectorPreset.NOTION.name, result.toolNames.joinToString("\n"))
                    McpSessionStore.putConnector(
                        McpConnectorState(
                            preset = McpConnectorPreset.NOTION,
                            url = NOTION_MCP_URL,
                            token = tokens.accessToken,
                            connected = true,
                            toolCount = result.toolNames.size
                        )
                    )
                } else {
                    Toast.makeText(this@McpHubActivity, R.string.mcp_oauth_failed, Toast.LENGTH_LONG).show()
                    if (McpSessionStore.connector(McpConnectorPreset.NOTION)?.connected != true) {
                        McpSessionStore.putConnector(
                            McpConnectorState(
                                preset = McpConnectorPreset.NOTION,
                                url = NOTION_MCP_URL,
                                connected = false,
                                lastError = true
                            )
                        )
                    }
                }
                render()
            }
        }
        return true
    }

    private fun startNotionOAuth() {
        Toast.makeText(this, R.string.mcp_testing, Toast.LENGTH_SHORT).show()
        runAsync {
            val client = McpOAuthClient()
            var clientId = McpOAuthStore.clientId(this@McpHubActivity, McpConnectorPreset.NOTION)
            if (clientId.isBlank()) {
                clientId = client.registerNotionClient().orEmpty()
                if (clientId.isNotBlank()) {
                    McpOAuthStore.saveClientId(this@McpHubActivity, McpConnectorPreset.NOTION, clientId)
                }
            }
            // A stored refresh token can reconnect without the browser.
            val refresh = McpOAuthStore.refresh(McpConnectorPreset.NOTION)
            val refreshed = if (clientId.isNotBlank() && refresh.isNotBlank()) {
                client.refreshNotion(clientId, refresh)
            } else {
                null
            }
            if (refreshed != null) {
                val result = remoteClient.probe(NOTION_MCP_URL, refreshed.accessToken)
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    if (result.ok && result.toolNames.isNotEmpty()) {
                        McpOAuthStore.putRefresh(McpConnectorPreset.NOTION, refreshed.refreshToken)
                        McpSessionStore.ensureCache(McpOnDemandCache.get(this@McpHubActivity))
                            .put("manifest", McpConnectorPreset.NOTION.name, result.toolNames.joinToString("\n"))
                        McpSessionStore.putConnector(
                            McpConnectorState(
                                preset = McpConnectorPreset.NOTION,
                                url = NOTION_MCP_URL,
                                token = refreshed.accessToken,
                                connected = true,
                                toolCount = result.toolNames.size
                            )
                        )
                        render()
                        return@runOnUiThread
                    }
                    openNotionAuthorize(clientId)
                }
                return@runAsync
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (clientId.isBlank()) {
                    Toast.makeText(this@McpHubActivity, R.string.mcp_oauth_failed, Toast.LENGTH_LONG).show()
                } else {
                    openNotionAuthorize(clientId)
                }
            }
        }
    }

    private fun openNotionAuthorize(clientId: String) {
        val verifier = randomUrlSafe(48)
        val state = randomUrlSafe(24)
        McpOAuthStore.pending = PendingMcpOAuth(
            preset = McpConnectorPreset.NOTION,
            clientId = clientId,
            codeVerifier = verifier,
            state = state
        )
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    notionAuthorizeUrl(clientId, state, pkceChallenge(verifier)).toUri()
                )
            )
        } catch (_: ActivityNotFoundException) {
            McpOAuthStore.pending = null
            Toast.makeText(this, R.string.mcp_oauth_failed, Toast.LENGTH_LONG).show()
        }
    }

    // Google Workspace: one-tap sign-in via Play Services AuthorizationClient
    // with the owner's Android OAuth client (package + SHA-1 matched by
    // Google). No URL/API-key/Client-ID field ever. Access token memory-only;
    // reconnect re-authorizes silently when consent already exists.
    private fun startGoogleOAuth() {
        Toast.makeText(this, R.string.mcp_testing, Toast.LENGTH_SHORT).show()
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(GOOGLE_OAUTH_SCOPES.map { Scope(it) })
            .build()
        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { result ->
                if (isDestroyed || isFinishing) return@addOnSuccessListener
                val pendingIntent = result.pendingIntent
                if (result.hasResolution() && pendingIntent != null) {
                    try {
                        startIntentSenderForResult(
                            pendingIntent.intentSender, GOOGLE_AUTH_REQUEST_CODE,
                            null, 0, 0, 0
                        )
                    } catch (_: Exception) {
                        googleAuthFailed()
                    }
                } else {
                    connectGoogleWithToken(result.accessToken.orEmpty())
                }
            }
            .addOnFailureListener {
                if (!isDestroyed && !isFinishing) googleAuthFailed()
            }
    }

    @Deprecated("Activity result for Google authorization resolution")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != GOOGLE_AUTH_REQUEST_CODE) return
        val token = try {
            Identity.getAuthorizationClient(this)
                .getAuthorizationResultFromIntent(data).accessToken.orEmpty()
        } catch (_: Exception) {
            ""
        }
        connectGoogleWithToken(token)
    }

    private fun connectGoogleWithToken(accessToken: String) {
        if (accessToken.isBlank()) {
            googleAuthFailed()
            return
        }
        runAsync {
            val result = remoteClient.probe(GOOGLE_MCP_GMAIL_URL, accessToken)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (result.ok && result.toolNames.isNotEmpty()) {
                    McpSessionStore.ensureCache(McpOnDemandCache.get(this@McpHubActivity))
                        .put(
                            "manifest", McpConnectorPreset.GOOGLE_WORKSPACE.name,
                            result.toolNames.joinToString("\n")
                        )
                    McpSessionStore.putConnector(
                        McpConnectorState(
                            preset = McpConnectorPreset.GOOGLE_WORKSPACE,
                            url = GOOGLE_MCP_GMAIL_URL,
                            token = accessToken,
                            connected = true,
                            toolCount = result.toolNames.size
                        )
                    )
                } else {
                    googleAuthFailed()
                }
                render()
            }
        }
    }

    private fun googleAuthFailed() {
        if (isDestroyed || isFinishing) return
        // Cancel/failure must not wipe a previously working connection.
        Toast.makeText(this, R.string.mcp_oauth_failed, Toast.LENGTH_LONG).show()
        if (McpSessionStore.connector(McpConnectorPreset.GOOGLE_WORKSPACE)?.connected != true) {
            McpSessionStore.putConnector(
                McpConnectorState(
                    preset = McpConnectorPreset.GOOGLE_WORKSPACE,
                    url = GOOGLE_MCP_GMAIL_URL,
                    connected = false,
                    lastError = true
                )
            )
        }
        render()
    }

    override fun onStart() {
        super.onStart()
        McpSessionStore.approvalQueue.addListener(queueListener)
        render()
    }

    override fun onStop() {
        McpSessionStore.approvalQueue.removeListener(queueListener)
        super.onStop()
    }

    override fun onDestroy() {
        deviceFlowCancel?.set(true)
        deviceFlowDialog?.dismiss()
        deviceFlowDialog = null
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun render(): Unit = with(ui) {
        val root = column().apply {
            setBackgroundColor(ink)
            setOnApplyWindowInsetsListener { window, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                window.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            val margin = pageMargin(580)
            // Top bar: back button + scrollable pill tabs mirroring the screenshot layout in Freedive colors.
            val topBar = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(8))
                addView(iconButton(R.drawable.pip_back, R.string.pip_back, card).apply {
                    setOnClickListener { finish() }
                })
                val pendingApprovals = McpSessionStore.approvalQueue.pendingCount()
                val localLabel = if (pendingApprovals > 0) {
                    getString(R.string.mcp_tab_local_pending, getString(R.string.mcp_tab_local), pendingApprovals)
                } else getString(R.string.mcp_tab_local)
                val tabsRow = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(tabPill(R.string.mcp_tab_github, R.id.mcp_tab_github, Tab.GITHUB, McpSessionStore.github.connected))
                    addView(tabPill(R.string.mcp_tab_integrations, R.id.mcp_tab_integrations, Tab.INTEGRATIONS))
                    addView(tabPill(localLabel, R.id.mcp_tab_local, Tab.LOCAL, McpSessionStore.localHost != null || pendingApprovals > 0))
                    addView(tabPill(R.string.mcp_tab_skills, R.id.mcp_tab_skills, Tab.SKILLS))
                }
                addView(
                    HorizontalScrollView(context).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(tabsRow, WRAP_CONTENT, WRAP_CONTENT)
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                )
            }
            addView(topBar, MATCH_PARENT, WRAP_CONTENT)

            val scroll = ScrollView(context).apply {
                isFillViewport = true
                val body = column().apply {
                    setPadding(margin, dp(10), margin, dp(20))
                    when (currentTab) {
                        Tab.GITHUB -> buildGitHubTab(this)
                        Tab.INTEGRATIONS -> buildIntegrationsTab(this)
                        Tab.LOCAL -> buildLocalMcpTab(this)
                        Tab.SKILLS -> buildSkillsTab(this)
                    }
                }
                addView(body, MATCH_PARENT, WRAP_CONTENT)
            }
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

            // Keep the primary GitHub CI action anchored cleanly at the bottom on the GitHub tab.
            if (currentTab == Tab.GITHUB) {
                val gh = McpSessionStore.github
                val canRun = gh.connected && isValidGitHubRepo(gh.ownerRepo) && isValidWorkflowFile(gh.workflowFile) && !busy
                val footer = column().apply {
                    setPadding(margin, dp(8), margin, dp(14))
                    val action = button(R.string.mcp_github_run_ci, R.id.mcp_github_run_ci, if (canRun) primaryText else card).apply {
                        isEnabled = canRun
                        alpha = if (canRun) 1f else 0.55f
                        setTextColor(if (canRun) ink else muted)
                        setOnClickListener { confirmRunCi() }
                    }
                    line(action, 0)
                }
                addView(footer, MATCH_PARENT, WRAP_CONTENT)
            }
        }
        setContentView(root)
    }

    private fun ControlViews.tabPill(labelRes: Int, viewId: Int, tab: Tab, activeDot: Boolean = false): Button =
        tabPill(getString(labelRes), viewId, tab, activeDot)

    private fun ControlViews.tabPill(labelText: String, viewId: Int, tab: Tab, activeDot: Boolean = false): Button {
        val selected = currentTab == tab
        return Button(context).apply {
            id = viewId
            isAllCaps = false
            typeface = if (selected) strong else font
            textSize = 14f
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(if (selected) primaryText else muted)
            background = GradientDrawable().apply {
                setColor(if (selected) card else Color.TRANSPARENT)
                cornerRadius = dp(24).toFloat()
                if (selected) setStroke(dp(1), stroke)
            }
            val dot = if (activeDot) "● " else ""
            text = dot + labelText
            if (activeDot && !selected) setTextColor(mint)
            setOnClickListener {
                if (currentTab != tab) {
                    currentTab = tab
                    render()
                }
            }
        }.also {
            it.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = dp(6)
            }
        }
    }

    private fun ControlViews.dotView(active: Boolean, error: Boolean = false): View = View(context).apply {
        val color = when {
            error -> rose
            active -> mint
            else -> muted
        }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) }
    }

    private fun ControlViews.buildGitHubTab(target: LinearLayout) = with(target) {
        val gh = McpSessionStore.github
        line(title(R.string.mcp_github_heading, 22), 2)

        section(R.string.mcp_github_account_label)
        val accountBtn = button(R.string.mcp_github_connect_app, R.id.mcp_github_account,
            if (gh.connected) card else primaryText).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(if (gh.connected) primaryText else ink)
            if (gh.connected) {
                background = ripple(card, 16).also {
                    (it.getDrawable(0) as? GradientDrawable)?.setStroke(dp(1), stroke)
                }
            }
            text = when {
                gh.connected && gh.authLabel == NexusGitHubApp.NAME ->
                    getString(R.string.mcp_github_connected_app, gh.username)
                gh.connected -> "●  @${gh.username}"
                else -> getString(R.string.mcp_github_connect_app)
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.model_expand, 0)
            setOnClickListener {
                if (gh.connected) openGitHubAccountDialog() else startGitHubDeviceFlow()
            }
        }
        line(accountBtn, 6)
        if (!gh.connected) {
            row(
                button(R.string.mcp_github_install_app, color = card).apply {
                    setTextColor(mint)
                    textSize = 13f
                    setOnClickListener { openHttps(NexusGitHubApp.INSTALL_URL) }
                },
                button(R.string.mcp_github_use_token, color = card).apply {
                    setTextColor(muted)
                    textSize = 13f
                    setOnClickListener { openGitHubAccountDialog() }
                },
                gap = 8,
                stack = compact
            )
        }

        section(R.string.mcp_github_repo_label)
        val repoCard = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(14), dp(10), dp(6), dp(10))
            val repoText = column().apply {
                val repoTitle = TextView(context).apply {
                    id = R.id.mcp_github_repo
                    text = gh.ownerRepo.ifBlank { getString(R.string.mcp_github_repo_placeholder) }
                    textSize = 15f
                    typeface = strong
                    setTextColor(if (gh.ownerRepo.isNotBlank()) primaryText else muted)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(repoTitle)
                setOnClickListener { openGitHubRepoDialog() }
                minimumHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
            }
            addView(repoText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            val branchPill = TextView(context).apply {
                id = R.id.mcp_github_branch
                text = "● ${gh.branch}"
                textSize = 13f
                typeface = strong
                setTextColor(mint)
                background = shape(ink, 18).apply { setStroke(dp(1), stroke) }
                setPadding(dp(12), dp(8), dp(12), dp(8))
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setOnClickListener { openGitHubRepoDialog() }
            }
            addView(branchPill)

            addView(iconButton(R.drawable.model_next, R.string.mcp_github_open, card).apply {
                id = R.id.mcp_github_open
                setOnClickListener {
                    if (isValidGitHubRepo(gh.ownerRepo)) {
                        openHttps("https://github.com/${gh.ownerRepo.trim()}")
                    } else {
                        openGitHubRepoDialog()
                    }
                }
            })
        }
        line(repoCard, 6)

        val bound = ChatTasks.currentRepo()
        val chatRepoCard = column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), if (bound != null) mint else stroke) }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            line(label(size = 13, color = if (bound != null) mint else muted).apply {
                text = if (bound != null) getString(R.string.mcp_github_chat_bound, bound.ownerRepo, bound.branch)
                else getString(R.string.mcp_github_chat_unbound)
            }, 0)
            val canBindSelected = isValidGitHubRepo(gh.ownerRepo) &&
                (bound == null || !bound.allowsRepo(gh.ownerRepo) || bound.branch != gh.branch)
            if (canBindSelected) {
                line(button(R.string.mcp_github_chat_bind, color = ink).apply {
                    setTextColor(mint)
                    textSize = 13f
                    setOnClickListener {
                        ChatTasks.bindRepo(ChatRepoBinding(gh.ownerRepo, gh.branch))
                        render()
                    }
                }, 8)
            }
            if (bound != null) {
                line(button(R.string.mcp_github_chat_unbind, color = Color.TRANSPARENT).apply {
                    setTextColor(rose)
                    textSize = 13f
                    setOnClickListener {
                        ChatTasks.unbindRepo()
                        render()
                    }
                }, 4)
            }
        }
        line(chatRepoCard, 8)

        if (gh.connected) {
            line(button(R.string.mcp_github_create_repo, R.id.mcp_github_create_repo, card).apply {
                setTextColor(mint)
                isEnabled = !busy
                setOnClickListener { openCreateRepoDialog() }
            }, 8)
            if (isValidGitHubRepo(gh.ownerRepo)) {
                line(button(R.string.mcp_github_deploy_pages, R.id.mcp_github_deploy_pages, card).apply {
                    setTextColor(mint)
                    isEnabled = !busy
                    setOnClickListener { confirmDeploy(pages = true) }
                }, 8)
                line(button(R.string.mcp_github_build_android, R.id.mcp_github_build_android, card).apply {
                    setTextColor(mint)
                    isEnabled = !busy
                    setOnClickListener { confirmDeploy(pages = false) }
                }, 8)
            }
        }

        val syncHeader = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val left = label(R.string.mcp_github_sync_label, 14).apply { typeface = strong }
            addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val checked = gh.snapshot?.let {
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it.checkedAtMs))
                getString(R.string.mcp_github_last_checked, time)
            } ?: getString(R.string.mcp_github_not_checked)
            addView(label(size = 12).apply { text = checked })
        }
        line(syncHeader, 20)

        val statusCard = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(14), dp(12), dp(14))
            val message = when {
                busy -> getString(R.string.mcp_github_status_checking)
                !gh.connected -> getString(R.string.mcp_github_status_disconnected)
                gh.snapshot != null -> {
                    val snap = gh.snapshot
                    buildString {
                        append(getString(R.string.mcp_github_status_summary, snap.commitSummary, snap.ciSummary))
                        snap.latestReleaseTag?.let { append(getString(R.string.mcp_github_status_release, it)) }
                    }
                }
                else -> getString(R.string.mcp_github_status_connected, gh.username)
            }
            addView(
                TextView(context).apply {
                    text = message
                    textSize = 14f
                    typeface = font
                    setTextColor(primaryText)
                    setLineSpacing(dp(3).toFloat(), 1f)
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            )
            addView(iconButton(R.drawable.model_next, R.string.mcp_github_refresh, card).apply {
                id = R.id.mcp_github_refresh
                setOnClickListener {
                    if (!gh.connected) openGitHubAccountDialog()
                    else if (!isValidGitHubRepo(gh.ownerRepo)) openGitHubRepoDialog()
                    else refreshGitHubStatus()
                }
            })
        }
        line(statusCard, 8)

        gh.snapshot?.latestReleaseUrl?.let { url ->
            line(button(R.string.mcp_github_open_release, color = card).apply {
                setTextColor(mint)
                setOnClickListener { openHttps(url) }
            }, 10)
        }
        line(label(R.string.mcp_github_info_note, 13), 14)
    }

    private fun ControlViews.buildIntegrationsTab(target: LinearLayout) = with(target) {
        line(label(R.string.mcp_integrations_note, 14), 4)
        for (preset in McpConnectorPreset.entries) {
            val isGithub = preset == McpConnectorPreset.GITHUB
            val state = McpSessionStore.connector(preset)
            val connected = if (isGithub) McpSessionStore.github.connected else state?.connected == true
            val error = !isGithub && state?.lastError == true
            val statusText = when {
                isGithub && McpSessionStore.github.connected -> "@${McpSessionStore.github.username}"
                isGithub -> getString(R.string.mcp_state_off)
                state == null -> when (effectiveAvailability(preset)) {
                    McpPresetAvailability.READY_NO_KEY -> getString(R.string.mcp_state_ready)
                    McpPresetAvailability.OAUTH_READY -> getString(R.string.mcp_state_oauth_ready)
                    McpPresetAvailability.OFFLINE_READY -> getString(R.string.mcp_state_offline_ready)
                    McpPresetAvailability.PROXY_PENDING -> getString(R.string.mcp_state_proxy_pending)
                    McpPresetAvailability.SETUP_PENDING -> getString(R.string.mcp_state_setup_pending)
                    McpPresetAvailability.NEEDS_KEY -> getString(R.string.mcp_state_needs_key)
                    McpPresetAvailability.NEEDS_OAUTH -> getString(R.string.mcp_state_needs_oauth)
                    McpPresetAvailability.LOCAL_ONLY -> getString(R.string.mcp_state_local_only)
                    McpPresetAvailability.CUSTOM -> getString(R.string.mcp_state_off)
                }
                state.connected && McpSessionStore.ensureCache(McpOnDemandCache.get(this@McpHubActivity))
                    .get("manifest", preset.name).isNullOrBlank() ->
                    getString(R.string.mcp_state_reconnect)
                state.connected -> getString(R.string.mcp_state_connected, state.toolCount)
                state.lastError -> getString(R.string.mcp_state_failed)
                else -> getString(R.string.mcp_state_configured)
            }
            val cardRow = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = ripple(card, 16).also {
                    (it.getDrawable(0) as? GradientDrawable)?.setStroke(dp(1), stroke)
                }
                setPadding(dp(16), dp(14), dp(14), dp(14))
                minimumHeight = dp(64)
                addView(dotView(connected, error))
                val textCol = column().apply {
                    addView(TextView(context).apply {
                        text = preset.title
                        textSize = 15f
                        typeface = strong
                        setTextColor(primaryText)
                    })
                    addView(TextView(context).apply {
                        text = "${getString(preset.descriptionRes)} · $statusText"
                        textSize = 13f
                        typeface = font
                        setTextColor(muted)
                    })
                }
                addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(TextView(context).apply {
                    text = "›"
                    textSize = 20f
                    setTextColor(muted)
                })
                setOnClickListener {
                    if (isGithub) {
                        currentTab = Tab.GITHUB
                        render()
                    } else {
                        openConnectorDialog(preset)
                    }
                }
            }
            line(cardRow, 10)
        }
    }

    private fun ControlViews.buildLocalMcpTab(target: LinearLayout) = with(target) {
        val host = McpSessionStore.localHost
        val running = host != null
        val queue = McpSessionStore.approvalQueue
        val backend = AndroidMobileMcpBackend(this@McpHubActivity)
        val driver = AndroidAccessibilityBridgeDriver(this@McpHubActivity, queue)
        line(label(R.string.mcp_local_note, 14), 4)

        val statusCard = column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            val statusLine = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(dotView(running))
                addView(TextView(context).apply {
                    text = if (running) getString(R.string.mcp_local_running, host.endpointUrl)
                    else getString(R.string.mcp_local_stopped)
                    textSize = 14f
                    typeface = strong
                    setTextColor(primaryText)
                })
            }
            addView(statusLine)
            line(label(size = 12, color = mint).apply {
                text = getString(R.string.mcp_local_sdk_badge, MCP_KOTLIN_SDK_VERSION)
            }, 6)
            line(button(if (running) R.string.mcp_local_stop else R.string.mcp_local_start, R.id.mcp_local_toggle,
                if (running) rose else primaryText).apply {
                setTextColor(ink)
                setOnClickListener {
                    if (running) {
                        McpSessionStore.stopLocalHost()
                    } else {
                        try {
                            McpSessionStore.startLocalHost(backend, driver)
                        } catch (_: Exception) {
                            Toast.makeText(this@McpHubActivity, R.string.mcp_local_start_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                    render()
                }
            }, 10)
            if (running) {
                row(
                    button(R.string.mcp_local_copy_url, color = ink).apply {
                        setTextColor(mint)
                        textSize = 13f
                        setOnClickListener {
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("Freedive MCP URL", host.endpointUrl))
                            Toast.makeText(this@McpHubActivity, R.string.mcp_local_url_copied, Toast.LENGTH_SHORT).show()
                        }
                    },
                    button(R.string.mcp_local_emergency_stop, color = ink).apply {
                        setTextColor(rose)
                        textSize = 13f
                        setOnClickListener {
                            val cancelled = queue.pendingCount()
                            McpSessionStore.stopLocalHost()
                            Toast.makeText(
                                this@McpHubActivity,
                                getString(R.string.mcp_local_emergency_done, cancelled),
                                Toast.LENGTH_SHORT
                            ).show()
                            render()
                        }
                    },
                    stack = compact
                )
            }
        }
        line(statusCard, 12)

        section(R.string.mcp_local_a11y_label)
        val a11yReady = driver.isConnected()
        val activePkg = if (a11yReady) ControlService.connected?.tree?.snapshot()?.packageName else null
        val a11yCard = column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            val header = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(dotView(a11yReady, error = !a11yReady))
                addView(TextView(context).apply {
                    text = when {
                        !a11yReady -> getString(R.string.mcp_local_a11y_off)
                        activePkg != null -> getString(R.string.mcp_local_a11y_ready, activePkg)
                        else -> getString(R.string.mcp_local_a11y_ready_none)
                    }
                    textSize = 13f
                    typeface = strong
                    setTextColor(primaryText)
                })
            }
            addView(header)
            if (!a11yReady) {
                line(button(R.string.mcp_local_a11y_open, color = ink).apply {
                    setTextColor(mint)
                    textSize = 13f
                    setOnClickListener { startActivity(Intent(this@McpHubActivity, PipSetup::class.java)) }
                }, 10)
            } else {
                line(button(R.string.mcp_local_read_ui, color = ink).apply {
                    setTextColor(mint)
                    textSize = 13f
                    setOnClickListener {
                        lastUiSnapshot = when (val read = driver.readUiTree()) {
                            is McpUiReadResult.Ok -> getString(
                                R.string.mcp_local_ui_result,
                                read.snapshot.packageName,
                                read.snapshot.nodes.size
                            )
                            is McpUiReadResult.Unavailable -> getString(R.string.mcp_local_ui_unavailable, read.reason)
                        }
                        render()
                    }
                }, 10)
            }
            lastUiSnapshot?.let { line(label(size = 13, color = mint).apply { text = it }, 8) }
        }
        line(a11yCard, 8)

        section(R.string.mcp_local_approvals_label)
        val pending = queue.pending()
        if (pending.isEmpty()) {
            line(column().apply {
                background = shape(card, 16).apply { setStroke(dp(1), stroke) }
                setPadding(dp(16), dp(14), dp(16), dp(14))
                line(label(R.string.mcp_local_approvals_empty, 13), 0)
            }, 6)
        } else {
            for (req in pending) {
                val approvalCard = column().apply {
                    background = shape(card, 16).apply { setStroke(dp(1), mint) }
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    line(TextView(context).apply {
                        text = req.kind.wireName.uppercase()
                        textSize = 13f
                        typeface = strong
                        setTextColor(mint)
                    }, 0)
                    line(label(size = 14, color = primaryText).apply {
                        text = getString(R.string.mcp_local_approval_target, req.target)
                    }, 6)
                    req.expectedPackage?.let { pkg ->
                        line(label(size = 13).apply {
                            text = getString(R.string.mcp_local_approval_app, pkg)
                        }, 4)
                    }
                    req.text?.let { typed ->
                        line(label(size = 13).apply {
                            text = getString(R.string.mcp_local_approval_text, typed)
                        }, 4)
                    }
                    line(label(R.string.mcp_local_approval_hint, 12), 6)
                    row(
                        button(R.string.mcp_local_approve_once, color = primaryText).apply {
                            setTextColor(ink)
                            isEnabled = !busy
                            setOnClickListener {
                                busy = true
                                render()
                                val started = runAsync {
                                    try {
                                        queue.approveOnce(req.id) { approved ->
                                            driver.executeApproved(approved)
                                        }
                                    } finally {
                                        runOnUiThread {
                                            busy = false
                                            if (!isDestroyed && !isFinishing) render()
                                        }
                                    }
                                }
                                if (!started) {
                                    busy = false
                                    render()
                                }
                            }
                        },
                        button(R.string.mcp_local_deny, color = ink).apply {
                            setTextColor(rose)
                            setOnClickListener {
                                queue.deny(req.id)
                                render()
                            }
                        },
                        stack = compact
                    )
                }
                line(approvalCard, 8)
            }
        }

        section(R.string.mcp_local_token_label)
        val tokenCard = column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            val tokenValue = McpSessionStore.localToken.headerValue()
            addView(TextView(context).apply {
                text = if (showLocalToken) tokenValue else "••••••••••••••••••••••••"
                textSize = 13f
                typeface = font
                setTextColor(primaryText)
            })
            row(
                button(if (showLocalToken) R.string.mcp_local_hide else R.string.mcp_local_show, color = ink).apply {
                    setTextColor(primaryText)
                    setOnClickListener {
                        showLocalToken = !showLocalToken
                        render()
                    }
                },
                button(R.string.mcp_local_copy, color = ink).apply {
                    setTextColor(mint)
                    setOnClickListener {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("MCP pairing token", tokenValue))
                        Toast.makeText(this@McpHubActivity, R.string.mcp_local_copied, Toast.LENGTH_SHORT).show()
                    }
                },
                stack = compact
            )
            line(button(R.string.mcp_local_rotate, color = Color.TRANSPARENT).apply {
                setTextColor(rose)
                setOnClickListener {
                    McpSessionStore.rotateLocalToken()
                    showLocalToken = false
                    render()
                }
            }, 4)
        }
        line(tokenCard, 6)

        line(button(R.string.mcp_local_check, R.id.mcp_local_check, card).apply {
            setTextColor(mint)
            setOnClickListener {
                val status = backend.deviceStatus()
                lastDeviceStatus = getString(
                    R.string.mcp_local_status_result,
                    status.batteryPercent,
                    getString(if (status.charging) R.string.mcp_local_charging else R.string.mcp_local_not_charging),
                    getString(if (status.online) R.string.mcp_local_online else R.string.mcp_local_offline),
                    getString(if (status.screenInteractive) R.string.mcp_local_screen_on else R.string.mcp_local_screen_off)
                )
                render()
            }
        }, 12)
        lastDeviceStatus?.let { line(label(size = 14, color = mint).apply { text = it }, 6) }

        section(R.string.mcp_local_tools_title)
        val tools = listOf(
            "read_ui_tree · Privacy-scrubbed active Accessibility UI tree",
            "propose_action · Queue one action (open_app, tap, long_press, type, scroll, back)",
            "get_action_status · Check approval & verified execution result",
            "device_status · Battery, network, screen, Accessibility & foreground app",
            "list_installed_apps · Launchable app names & packages",
            "search_skills · Offline DivePilot app hints (max 5)",
            "plan_mobile_goal · Sequential step breakdown & approval flags",
            "memory_save / memory_recall · 24h auto-expiring notes (no secrets)",
            "sequential_think · Bounded multi-step reasoning trace",
            "fetch_url · HTTPS-only clean webpage text (24h cache, SSRF-safe)"
        )
        line(column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            tools.forEachIndexed { idx, lineText ->
                line(label(size = 13).apply { text = lineText }, if (idx == 0) 0 else 8)
            }
        }, 6)

        section(R.string.mcp_cache_label)
        val cache = McpSessionStore.ensureCache(McpOnDemandCache.get(this@McpHubActivity))
        val cacheStats = cache.stats()
        val kbUsed = (cacheStats.totalBytes / 1024L).toInt()
        line(column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            line(label(size = 13, color = primaryText).apply {
                text = getString(R.string.mcp_cache_summary, cacheStats.entries, kbUsed)
            }, 0)
            line(button(R.string.mcp_cache_clear, color = ink).apply {
                setTextColor(rose)
                textSize = 13f
                isEnabled = cacheStats.entries > 0
                alpha = if (cacheStats.entries > 0) 1f else 0.5f
                setOnClickListener {
                    val deleted = cache.clearAll()
                    Toast.makeText(
                        this@McpHubActivity,
                        getString(R.string.mcp_cache_cleared, deleted),
                        Toast.LENGTH_SHORT
                    ).show()
                    render()
                }
            }, 8)
        }, 6)

        section(R.string.mcp_local_activity_label)
        val logs = queue.activity().take(8)
        line(column().apply {
            background = shape(card, 16).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            if (logs.isEmpty()) {
                line(label(R.string.mcp_local_activity_empty, 13), 0)
            } else {
                logs.forEachIndexed { idx, entry ->
                    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(entry.timestampMs))
                    line(label(size = 12).apply {
                        text = "$time · ${entry.event} · ${entry.detail}"
                    }, if (idx == 0) 0 else 6)
                }
                line(button(R.string.mcp_local_clear_log, color = Color.TRANSPARENT).apply {
                    setTextColor(rose)
                    setOnClickListener {
                        queue.clearHistory()
                        render()
                    }
                }, 6)
            }
        }, 6)
    }

    private fun ControlViews.buildSkillsTab(target: LinearLayout) = with(target) {
        line(label(R.string.mcp_skills_note, 14), 4)
        val input = field(R.string.mcp_skills_search_hint, R.id.mcp_skill_search).apply {
            setText(skillQuery)
        }
        line(input, 10)
        line(button(R.string.mcp_skills_search_btn, color = primaryText).apply {
            setTextColor(ink)
            setOnClickListener {
                skillQuery = input.text.toString().trim()
                skillResults = if (!BundledSkills.enabled(this@McpHubActivity)) emptyList()
                else BundledSkills.search(this@McpHubActivity, skillQuery, limit = 5)
                render()
            }
        }, 8)
        if (!BundledSkills.enabled(this@McpHubActivity)) {
            line(label(R.string.mcp_skills_disabled, 14, rose), 10)
        } else if (skillQuery.isNotEmpty()) {
            if (skillResults.isEmpty()) {
                line(label(R.string.mcp_skills_empty, 14), 10)
            } else {
                line(column().apply {
                    background = shape(card, 16).apply { setStroke(dp(1), stroke) }
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    skillResults.forEachIndexed { idx, rule ->
                        line(label(size = 13, color = primaryText).apply { text = "• $rule" }, if (idx == 0) 0 else 8)
                    }
                }, 10)
            }
        }
        line(button(R.string.mcp_skills_open, color = card).apply {
            setTextColor(mint)
            setOnClickListener { startActivity(Intent(this@McpHubActivity, PipSkills::class.java)) }
        }, 16)
    }

    private fun startGitHubDeviceFlow() {
        deviceFlowCancel?.set(true)
        val cancelled = AtomicBoolean(false)
        deviceFlowCancel = cancelled
        Toast.makeText(this, R.string.mcp_github_device_starting, Toast.LENGTH_SHORT).show()
        runAsync {
            val challenge = deviceFlowClient.requestChallenge()
            runOnUiThread {
                if (isDestroyed || isFinishing || cancelled.get()) return@runOnUiThread
                if (challenge == null) {
                    Toast.makeText(this, R.string.mcp_github_device_failed, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                showDeviceFlowDialog(challenge, cancelled)
            }
        }
    }

    private fun showDeviceFlowDialog(challenge: GitHubDeviceChallenge, cancelled: AtomicBoolean) = with(ui) {
        val statusText = label(size = 13, color = mint).apply {
            text = getString(R.string.mcp_github_device_waiting, challenge.expiresInSeconds)
        }
        val codeText = TextView(this@McpHubActivity).apply {
            text = challenge.userCode
            textSize = 26f
            typeface = strong
            gravity = Gravity.CENTER
            setTextColor(primaryText)
            background = shape(card, 14).apply { setStroke(dp(1), stroke) }
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val copyAndOpen = button(R.string.mcp_github_device_copy_open, color = primaryText).apply {
            setTextColor(ink)
            setOnClickListener {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("GitHub device code", challenge.userCode))
                Toast.makeText(this@McpHubActivity, R.string.mcp_github_device_copied, Toast.LENGTH_SHORT).show()
                if (isAllowedGitHubAuthUrl(challenge.verificationUri)) {
                    openHttps(challenge.verificationUri)
                }
            }
        }
        val installBtn = button(R.string.mcp_github_install_app, color = card).apply {
            setTextColor(mint)
            textSize = 13f
            setOnClickListener { openHttps(NexusGitHubApp.INSTALL_URL) }
        }
        val box = column().apply {
            setPadding(dp(20), dp(10), dp(20), 0)
            line(label(R.string.mcp_github_device_note, 13), 0)
            line(codeText, 12)
            line(copyAndOpen, 12)
            line(installBtn, 8)
            line(statusText, 12)
        }
        deviceFlowDialog?.dismiss()
        val dialog = AlertDialog.Builder(this@McpHubActivity)
            .setTitle(R.string.mcp_github_device_title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }
            .setOnCancelListener { cancelled.set(true) }
            .show()
        dialog.setOnDismissListener { if (deviceFlowDialog === dialog) deviceFlowDialog = null }
        deviceFlowDialog = dialog

        runAsync {
            val pollResult = deviceFlowClient.awaitAuthorization(challenge, cancelled) { remaining ->
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && dialog.isShowing) {
                        statusText.text = getString(R.string.mcp_github_device_waiting, remaining)
                    }
                }
            }
            when (pollResult) {
                is GitHubDevicePollResult.Authorized -> {
                    val token = pollResult.tokenValue()
                    val username = githubClient.verifyAccount(token)
                    val repos = if (username != null) githubClient.listAccessibleRepos(token) else emptyList()
                    runOnUiThread {
                        if (isDestroyed || isFinishing || cancelled.get()) return@runOnUiThread
                        if (dialog.isShowing) dialog.dismiss()
                        if (username == null) {
                            Toast.makeText(this@McpHubActivity, R.string.mcp_github_bad_token, Toast.LENGTH_LONG).show()
                        } else {
                            val current = McpSessionStore.github
                            val chosenRepo = current.ownerRepo.takeIf { isValidGitHubRepo(it) }
                                ?: repos.firstOrNull().orEmpty()
                            McpSessionStore.github = GitHubSessionState(
                                username = username,
                                token = token,
                                ownerRepo = chosenRepo,
                                branch = current.branch,
                                workflowFile = current.workflowFile,
                                authLabel = NexusGitHubApp.NAME,
                                accessibleRepos = repos
                            )
                            render()
                            if (isValidGitHubRepo(chosenRepo)) refreshGitHubStatus()
                        }
                    }
                }
                GitHubDevicePollResult.Cancelled -> Unit
                GitHubDevicePollResult.Denied -> runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        if (dialog.isShowing) dialog.dismiss()
                        Toast.makeText(this@McpHubActivity, R.string.mcp_github_device_denied, Toast.LENGTH_LONG).show()
                    }
                }
                GitHubDevicePollResult.Expired -> runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        if (dialog.isShowing) dialog.dismiss()
                        Toast.makeText(this@McpHubActivity, R.string.mcp_github_device_expired, Toast.LENGTH_LONG).show()
                    }
                }
                is GitHubDevicePollResult.Failed -> runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        if (dialog.isShowing) dialog.dismiss()
                        Toast.makeText(this@McpHubActivity, R.string.mcp_github_device_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun openGitHubAccountDialog() = with(ui) {
        val current = McpSessionStore.github
        val tokenInput = field(R.string.mcp_github_token_hint, View.generateViewId()).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            typeface = font
            if (current.authLabel != NexusGitHubApp.NAME) setText(current.token)
        }
        val box = column().apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            line(label(R.string.mcp_github_token_note, 13), 0)
            line(tokenInput, 10)
        }
        val builder = AlertDialog.Builder(this@McpHubActivity)
            .setTitle(R.string.mcp_github_token_label)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mcp_github_verify) { _, _ ->
                val token = tokenInput.text.toString().trim()
                tokenInput.text.clear()
                if (token.isEmpty()) {
                    Toast.makeText(this@McpHubActivity, R.string.mcp_github_bad_token, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                Toast.makeText(this@McpHubActivity, R.string.mcp_github_checking_token, Toast.LENGTH_SHORT).show()
                runAsync {
                    val username = githubClient.verifyAccount(token)
                    val repos = if (username != null) githubClient.listAccessibleRepos(token) else emptyList()
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        if (username == null) {
                            Toast.makeText(this@McpHubActivity, R.string.mcp_github_bad_token, Toast.LENGTH_LONG).show()
                        } else {
                            val latest = McpSessionStore.github
                            val chosenRepo = latest.ownerRepo.takeIf { isValidGitHubRepo(it) }
                                ?: repos.firstOrNull().orEmpty()
                            McpSessionStore.github = GitHubSessionState(
                                username = username,
                                token = token,
                                ownerRepo = chosenRepo,
                                branch = latest.branch,
                                workflowFile = latest.workflowFile,
                                authLabel = "Token",
                                accessibleRepos = repos
                            )
                            render()
                            if (isValidGitHubRepo(chosenRepo)) refreshGitHubStatus()
                        }
                    }
                }
            }
        if (current.connected) {
            builder.setNeutralButton(R.string.mcp_github_disconnect) { _, _ ->
                McpSessionStore.github = GitHubSessionState(
                    ownerRepo = current.ownerRepo,
                    branch = current.branch,
                    workflowFile = current.workflowFile
                )
                render()
            }
        }
        builder.show()
    }

    private fun openGitHubRepoDialog() {
        val current = McpSessionStore.github
        if (current.connected && current.accessibleRepos.isNotEmpty()) {
            val items = current.accessibleRepos.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(R.string.mcp_github_pick_repo)
                .setItems(items) { _, index ->
                    val chosen = items[index]
                    val latest = McpSessionStore.github
                    if (!latest.connected || latest.token != current.token) return@setItems
                    McpSessionStore.github = GitHubSessionState(
                        username = latest.username,
                        token = latest.token,
                        ownerRepo = chosen,
                        branch = latest.branch,
                        workflowFile = latest.workflowFile,
                        authLabel = latest.authLabel,
                        accessibleRepos = latest.accessibleRepos
                    )
                    render()
                    refreshGitHubStatus()
                }
                .setNeutralButton(R.string.mcp_github_enter_manual) { _, _ -> openManualRepoDialog() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            openManualRepoDialog()
        }
    }

    private fun openManualRepoDialog() = with(ui) {
        val current = McpSessionStore.github
        val repoInput = field(R.string.mcp_github_repo_hint, View.generateViewId()).apply {
            setText(current.ownerRepo)
        }
        val branchInput = field(R.string.mcp_github_branch_hint, View.generateViewId()).apply {
            setText(current.branch)
        }
        val workflowInput = field(R.string.mcp_github_workflow_label, View.generateViewId()).apply {
            setText(current.workflowFile)
        }
        val box = column().apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            line(label(R.string.mcp_github_repo_label, 13), 0)
            line(repoInput, 4)
            line(label(R.string.mcp_github_branch_hint, 13), 8)
            line(branchInput, 4)
            line(label(R.string.mcp_github_workflow_label, 13), 8)
            line(workflowInput, 4)
        }
        AlertDialog.Builder(this@McpHubActivity)
            .setTitle(R.string.mcp_github_repo_label)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mcp_github_save_repo) { _, _ ->
                val repo = repoInput.text.toString().trim()
                val branch = branchInput.text.toString().trim().ifEmpty { "main" }
                val workflow = workflowInput.text.toString().trim().ifEmpty { "android.yml" }
                if (!isValidGitHubRepo(repo) || !isValidGitHubBranch(branch) || !isValidWorkflowFile(workflow)) {
                    Toast.makeText(this@McpHubActivity, R.string.mcp_github_bad_repo, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val latest = McpSessionStore.github
                McpSessionStore.github = GitHubSessionState(
                    username = latest.username,
                    token = latest.token,
                    ownerRepo = repo,
                    branch = branch,
                    workflowFile = workflow,
                    authLabel = latest.authLabel,
                    accessibleRepos = latest.accessibleRepos
                )
                render()
                if (latest.connected) refreshGitHubStatus()
            }
            .show()
    }

    private fun openCreateRepoDialog(): Unit = with(ui) {
        val current = McpSessionStore.github
        if (!current.connected) return
        val nameInput = field(R.string.mcp_github_create_name_hint, View.generateViewId())
        val descInput = field(R.string.mcp_github_create_desc_hint, View.generateViewId())
        val privateCheck = CheckBox(this@McpHubActivity).apply {
            setText(R.string.mcp_github_create_private)
            setTextColor(primaryText)
            isChecked = true
            minHeight = dp(48)
        }
        val readmeCheck = CheckBox(this@McpHubActivity).apply {
            setText(R.string.mcp_github_create_readme)
            setTextColor(primaryText)
            isChecked = true
            minHeight = dp(48)
        }
        val bindCheck = CheckBox(this@McpHubActivity).apply {
            setText(R.string.mcp_github_create_bind)
            setTextColor(primaryText)
            isChecked = true
            minHeight = dp(48)
        }
        val box = column().apply {
            setPadding(dp(20), dp(10), dp(20), 0)
            line(nameInput, 0)
            line(descInput, 8)
            line(privateCheck, 8)
            line(readmeCheck, 2)
            line(bindCheck, 2)
        }
        AlertDialog.Builder(this@McpHubActivity)
            .setTitle(R.string.mcp_github_create_repo)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mcp_github_create_action) { _, _ ->
                val name = nameInput.text.toString().trim()
                val desc = descInput.text.toString().trim()
                val isPrivate = privateCheck.isChecked
                val autoInit = readmeCheck.isChecked
                val bindNow = bindCheck.isChecked
                if (!isValidNewRepoName(name)) {
                    Toast.makeText(this@McpHubActivity, R.string.mcp_github_bad_repo_name, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                busy = true
                render()
                Toast.makeText(this@McpHubActivity, R.string.mcp_github_creating_repo, Toast.LENGTH_SHORT).show()
                val started = runAsync {
                    try {
                        val created = githubClient.createRepository(current.token, name, desc, isPrivate, autoInit)
                        runOnUiThread {
                            busy = false
                            if (isDestroyed || isFinishing) return@runOnUiThread
                            val latest = McpSessionStore.github
                            if (latest.token != current.token || !latest.connected) {
                                render()
                                return@runOnUiThread
                            }
                            if (created == null) {
                                Toast.makeText(this@McpHubActivity, R.string.mcp_github_create_failed, Toast.LENGTH_LONG).show()
                                render()
                                return@runOnUiThread
                            }
                            val updatedRepos = (listOf(created.fullName) + latest.accessibleRepos).distinct()
                            McpSessionStore.github = GitHubSessionState(
                                username = latest.username,
                                token = latest.token,
                                ownerRepo = created.fullName,
                                branch = created.defaultBranch,
                                workflowFile = latest.workflowFile,
                                authLabel = latest.authLabel,
                                accessibleRepos = updatedRepos
                            )
                            if (bindNow) {
                                ChatTasks.bindRepo(ChatRepoBinding(created.fullName, created.defaultBranch))
                            }
                            McpSessionStore.approvalQueue.recordActivity("github_create_repo", "Created ${created.fullName}")
                            Toast.makeText(
                                this@McpHubActivity,
                                getString(R.string.mcp_github_created_repo, created.fullName),
                                Toast.LENGTH_LONG
                            ).show()
                            render()
                            refreshGitHubStatus()
                        }
                    } catch (_: Exception) {
                        runOnUiThread {
                            busy = false
                            if (!isDestroyed && !isFinishing) {
                                Toast.makeText(this@McpHubActivity, R.string.mcp_github_create_failed, Toast.LENGTH_LONG).show()
                                render()
                            }
                        }
                    }
                }
                if (!started) {
                    busy = false
                    render()
                }
            }
            .show()
    }

    private fun refreshGitHubStatus() {
        val gh = McpSessionStore.github
        if (!gh.connected || !isValidGitHubRepo(gh.ownerRepo)) return
        busy = true
        render()
        val started = runAsync {
            val snap = try {
                githubClient.fetchStatus(gh.token, gh.ownerRepo, gh.branch)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                busy = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                val latest = McpSessionStore.github
                if (!latest.connected || latest.token != gh.token ||
                    latest.ownerRepo != gh.ownerRepo || latest.branch != gh.branch
                ) {
                    render()
                    return@runOnUiThread
                }
                if (snap == null) {
                    Toast.makeText(this@McpHubActivity, R.string.mcp_github_status_error, Toast.LENGTH_LONG).show()
                } else {
                    McpSessionStore.github = GitHubSessionState(
                        username = latest.username,
                        token = latest.token,
                        ownerRepo = latest.ownerRepo,
                        branch = latest.branch,
                        workflowFile = latest.workflowFile,
                        snapshot = snap,
                        authLabel = latest.authLabel,
                        accessibleRepos = latest.accessibleRepos
                    )
                }
                render()
            }
        }
        if (!started) {
            busy = false
            render()
        }
    }

    private fun confirmRunCi() {
        val gh = McpSessionStore.github
        if (!gh.connected || !isValidGitHubRepo(gh.ownerRepo) || !isValidWorkflowFile(gh.workflowFile)) return
        AlertDialog.Builder(this)
            .setTitle(R.string.mcp_github_run_ci)
            .setMessage(getString(R.string.mcp_github_run_ci_confirm, gh.workflowFile, gh.ownerRepo, gh.branch))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                busy = true
                render()
                val started = runAsync {
                    val ok = try {
                        githubClient.dispatchWorkflow(gh.token, gh.ownerRepo, gh.workflowFile, gh.branch)
                    } catch (_: Exception) {
                        false
                    }
                    runOnUiThread {
                        busy = false
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        Toast.makeText(
                            this@McpHubActivity,
                            if (ok) R.string.mcp_github_ci_started else R.string.mcp_github_ci_failed,
                            Toast.LENGTH_LONG
                        ).show()
                        render()
                    }
                }
                if (!started) {
                    busy = false
                    render()
                }
            }
            .show()
    }

    // Pushes only the reviewed built-in workflow template, then (for Pages)
    // enables Pages and dispatches the workflow. Explicit approval first.
    private fun confirmDeploy(pages: Boolean) {
        val gh = McpSessionStore.github
        if (!gh.connected || !isValidGitHubRepo(gh.ownerRepo) || !isValidGitHubBranch(gh.branch)) return
        val yaml = if (pages) pagesWorkflowYaml(gh.branch) else androidBuildWorkflowYaml(gh.branch)
        if (yaml == null) return
        val path = if (pages) PAGES_WORKFLOW_PATH else ANDROID_WORKFLOW_PATH
        val file = if (pages) PAGES_WORKFLOW_FILE else ANDROID_WORKFLOW_FILE
        val message = if (pages) {
            getString(
                R.string.mcp_github_deploy_confirm, gh.ownerRepo, gh.branch,
                expectedPagesUrl(gh.ownerRepo).orEmpty()
            )
        } else {
            getString(R.string.mcp_github_build_confirm, gh.ownerRepo, gh.branch)
        }
        AlertDialog.Builder(this)
            .setTitle(if (pages) R.string.mcp_github_deploy_pages else R.string.mcp_github_build_android)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val current = McpSessionStore.github
                if (!current.connected || current.token != gh.token ||
                    current.ownerRepo != gh.ownerRepo || current.branch != gh.branch
                ) return@setPositiveButton
                busy = true
                render()
                Toast.makeText(this, R.string.mcp_github_deploy_working, Toast.LENGTH_SHORT).show()
                val started = runAsync {
                    try {
                        // Preflight before any write: no partial state on failure.
                        val info = githubClient.repoInfo(gh.token, gh.ownerRepo)
                        val workflowExists = githubClient.repoFileExists(
                            gh.token, gh.ownerRepo, gh.branch, path
                        )
                        val existing = if (workflowExists == true) {
                            githubClient.readRepoFile(gh.token, gh.ownerRepo, gh.branch, path)
                        } else null
                        val entryExists = githubClient.repoFileExists(
                            gh.token, gh.ownerRepo, gh.branch,
                            if (pages) "index.html" else "gradlew"
                        )
                        val sessionNow = McpSessionStore.github
                        val preflightFailure = when {
                            !sessionNow.connected || sessionNow.token != gh.token ||
                                sessionNow.ownerRepo != gh.ownerRepo || sessionNow.branch != gh.branch -> "scope_changed"
                            info == null -> "repo_not_accessible"
                            info.second != gh.branch -> "not_default_branch"
                            pages && info.first -> "private_repo_pages_needs_public"
                            workflowExists == null -> "workflow_check_failed"
                            workflowExists && existing == null -> "existing_workflow_unreadable"
                            existing != null && existing.content != yaml -> "existing_workflow_differs"
                            entryExists == null -> "entry_check_failed"
                            pages && entryExists == false -> "no_index_html"
                            !pages && entryExists == false -> "no_gradlew"
                            else -> null
                        }
                        val pushed = when {
                            preflightFailure != null -> GitHubWriteResult.Error(preflightFailure)
                            existing != null && existing.content == yaml ->
                                GitHubWriteResult.Ok(path, existing.sha, deleted = false)
                            else -> githubClient.pushFile(
                                gh.token, gh.ownerRepo, gh.branch, path, yaml,
                                if (pages) "Add GitHub Pages deploy workflow" else "Add Android build workflow"
                            )
                        }
                        val failure: String? = when {
                            pushed is GitHubWriteResult.Error -> pushed.reason
                            pages -> githubClient.enablePages(gh.token, gh.ownerRepo)
                            else -> null
                        }
                        // A just-pushed workflow can take a few seconds to register.
                        var dispatched = false
                        if (failure == null) {
                            repeat(5) { attempt ->
                                if (!dispatched && !Thread.currentThread().isInterrupted && !isDestroyed && !isFinishing) {
                                    if (attempt > 0) {
                                        try {
                                            Thread.sleep(3_000)
                                        } catch (_: InterruptedException) {
                                            Thread.currentThread().interrupt()
                                            return@runAsync
                                        }
                                    }
                                    dispatched = githubClient.dispatchWorkflow(
                                        gh.token, gh.ownerRepo, file, gh.branch
                                    )
                                }
                            }
                        }
                        val pagesInfo = if (pages && failure == null && !Thread.currentThread().isInterrupted) {
                            githubClient.fetchPages(gh.token, gh.ownerRepo)
                        } else null
                        runOnUiThread {
                            busy = false
                            if (isDestroyed || isFinishing) return@runOnUiThread
                            val actionsUrl = "https://github.com/${gh.ownerRepo}/actions"
                            val text = when {
                                failure != null -> getString(R.string.mcp_github_deploy_failed, failure)
                                !dispatched -> getString(R.string.mcp_github_deploy_failed, "dispatch_failed")
                                pages -> getString(
                                    R.string.mcp_github_deploy_done,
                                    pagesInfo?.htmlUrl ?: expectedPagesUrl(gh.ownerRepo).orEmpty(),
                                    actionsUrl
                                )
                                else -> getString(R.string.mcp_github_build_done, actionsUrl)
                            }
                            McpSessionStore.approvalQueue.recordActivity(
                                if (pages) "github_pages_deploy" else "github_android_build",
                                "${gh.ownerRepo} ${failure ?: if (dispatched) "started" else "dispatch_failed"}"
                            )
                            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                            render()
                        }
                    } catch (_: Exception) {
                        runOnUiThread {
                            busy = false
                            if (!isDestroyed && !isFinishing) {
                                Toast.makeText(
                                    this,
                                    getString(R.string.mcp_github_deploy_failed, "unexpected_error"),
                                    Toast.LENGTH_LONG
                                ).show()
                                render()
                            }
                        }
                    }
                }
                if (!started) {
                    busy = false
                    render()
                }
            }
            .show()
    }

    private fun openConnectorDialog(preset: McpConnectorPreset) = with(ui) {
        val existing = McpSessionStore.connector(preset)
        val availability = effectiveAvailability(preset)
        // No preset shows an API-key field. Only Custom shows a URL field;
        // key-based services go through the Cloudflare proxy, OAuth signs in
        // in the browser, offline presets run on this phone.
        val showUrl = availability == McpPresetAvailability.CUSTOM
        val canConnect = showUrl ||
            preset == McpConnectorPreset.SHIZUKU_TERMUX ||
            availability == McpPresetAvailability.READY_NO_KEY ||
            availability == McpPresetAvailability.OAUTH_READY ||
            availability == McpPresetAvailability.OFFLINE_READY
        val urlInput = field(R.string.mcp_url_hint, View.generateViewId()).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(existing?.url ?: preset.defaultUrl)
        }
        val noteRes = when {
            preset == McpConnectorPreset.SHIZUKU_TERMUX -> R.string.mcp_preset_note_shizuku
            preset == McpConnectorPreset.ANDROID_SKILLS -> R.string.mcp_preset_note_android_skills
            preset == McpConnectorPreset.OBSCURA -> R.string.mcp_preset_note_obscura
            preset == McpConnectorPreset.NOTION -> R.string.mcp_preset_note_notion
            preset == McpConnectorPreset.GOOGLE_WORKSPACE -> R.string.mcp_preset_note_google
            preset == McpConnectorPreset.TAVILY &&
                availability == McpPresetAvailability.PROXY_PENDING -> R.string.mcp_preset_note_proxy_pending
            preset == McpConnectorPreset.TAVILY -> R.string.mcp_preset_note_proxy
            availability == McpPresetAvailability.CUSTOM -> R.string.mcp_preset_note_custom
            availability == McpPresetAvailability.READY_NO_KEY -> R.string.mcp_preset_note_ready
            availability == McpPresetAvailability.NEEDS_OAUTH -> R.string.mcp_preset_note_oauth
            availability == McpPresetAvailability.LOCAL_ONLY -> R.string.mcp_preset_note_local
            else -> null
        }
        val box = column().apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            if (noteRes != null) line(label(noteRes, 13), 0)
            if (showUrl) {
                line(label(R.string.mcp_url_label, 13), 8)
                line(urlInput, 4)
            }
        }
        val builder = AlertDialog.Builder(this@McpHubActivity)
            .setTitle(preset.title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
        if (canConnect) {
            builder.setPositiveButton(
                if (showUrl) R.string.mcp_test_connection else R.string.mcp_connect
            ) { _, _ ->
                when {
                    preset == McpConnectorPreset.NOTION -> startNotionOAuth()
                    preset == McpConnectorPreset.GOOGLE_WORKSPACE -> startGoogleOAuth()
                    availability == McpPresetAvailability.OFFLINE_READY ->
                        connectOfflinePreset(preset)
                    else -> {
                        val url = if (showUrl) urlInput.text.toString().trim()
                        else presetConnectUrl(preset)
                        if (!isValidMcpEndpoint(url)) {
                            Toast.makeText(
                                this@McpHubActivity, R.string.mcp_bad_url, Toast.LENGTH_LONG
                            ).show()
                            return@setPositiveButton
                        }
                        Toast.makeText(
                            this@McpHubActivity, R.string.mcp_testing, Toast.LENGTH_SHORT
                        ).show()
                        runAsync {
                            val result = remoteClient.probe(url)
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                if (result.ok && result.toolNames.isNotEmpty()) {
                                    McpSessionStore.ensureCache(
                                        McpOnDemandCache.get(this@McpHubActivity)
                                    ).put("manifest", preset.name, result.toolNames.joinToString("\n"))
                                }
                                if (result.error == "unauthorized") {
                                    Toast.makeText(
                                        this@McpHubActivity,
                                        R.string.mcp_state_auth_failed,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                McpSessionStore.putConnector(
                                    McpConnectorState(
                                        preset = preset,
                                        url = url,
                                        connected = result.ok,
                                        toolCount = result.toolNames.size,
                                        lastError = !result.ok
                                    )
                                )
                                render()
                            }
                        }
                    }
                }
            }
        }
        if (existing != null) {
            builder.setNeutralButton(R.string.mcp_remove) { _, _ ->
                McpSessionStore.removeConnector(preset)
                McpOAuthStore.clear(preset)
                McpSessionStore.ensureCache(McpOnDemandCache.get(this@McpHubActivity))
                    .remove("manifest", preset.name)
                render()
            }
        }
        builder.show()
    }

    // Offline presets connect instantly on-device: Android Skills searches the
    // bundled skill rules, the Obscura alternative fetches pages directly.
    private fun connectOfflinePreset(preset: McpConnectorPreset) {
        val tool = when (preset) {
            McpConnectorPreset.ANDROID_SKILLS -> {
                BundledSkills.setEnabled(this, true)
                "search_skills"
            }
            else -> "fetch_url"
        }
        McpSessionStore.ensureCache(McpOnDemandCache.get(this))
            .put("manifest", preset.name, tool)
        McpSessionStore.putConnector(
            McpConnectorState(
                preset = preset,
                url = "",
                connected = true,
                toolCount = 1
            )
        )
        render()
    }

    private fun openHttps(url: String) {
        if (!url.startsWith("https://")) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
        }
    }
}
