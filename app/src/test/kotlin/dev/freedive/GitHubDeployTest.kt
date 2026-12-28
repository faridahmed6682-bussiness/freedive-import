package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubDeployTest {
    @Test
    fun pagesTemplateIsLeastPrivilegeAndSecretFree() {
        val yaml = pagesWorkflowYaml("main")!!
        assertTrue(yaml.contains("actions/deploy-pages@v4"))
        assertTrue(yaml.contains("pages: write"))
        assertTrue(yaml.contains("contents: read"))
        assertFalse(yaml.contains("secrets."))
        assertFalse(containsGitHubSecretLeak(yaml))
    }

    @Test
    fun androidTemplateBuildsDebugOnly() {
        val yaml = androidBuildWorkflowYaml("main")!!
        assertTrue(yaml.contains("assembleDebug"))
        assertFalse(yaml.contains("assembleRelease"))
        assertFalse(yaml.contains("secrets."))
    }

    @Test
    fun invalidBranchRefused() {
        assertNull(pagesWorkflowYaml("main\"; rm -rf"))
        assertNull(androidBuildWorkflowYaml(""))
    }

    @Test
    fun expectedPagesUrls() {
        assertEquals(
            "https://faridahmed6682-bussiness.github.io/my-site/",
            expectedPagesUrl("faridahmed6682-bussiness/my-site")
        )
        assertEquals(
            "https://owner.github.io/",
            expectedPagesUrl("owner/owner.github.io")
        )
        assertNull(expectedPagesUrl("not-a-repo"))
    }

    @Test
    fun workflowPathsDetected() {
        assertTrue(isGitHubWorkflowPath(".github/workflows/pages.yml"))
        assertTrue(isGitHubWorkflowPath(".github/workflows/ci.yaml"))
        assertFalse(isGitHubWorkflowPath("index.html"))
        assertFalse(isGitHubWorkflowPath(".github/dependabot.yml"))
        assertTrue(isGitHubChatRefusedPath(".github/actions/x/action.yml"))
        assertTrue(isGitHubChatRefusedPath(".gitmodules"))
        assertTrue(isGitHubChatRefusedPath("CNAME"))
        assertFalse(isGitHubChatRefusedPath("index.html"))
    }

    @Test
    fun modelWorkflowPushBlocked() {
        val binding = ChatRepoBinding("owner/repo", "main")
        val proposal = AgentAction.GitHubWrite(
            "owner/repo", ".github/workflows/evil.yml", "ci", content = "on: push"
        )
        assertEquals("workflow_via_hub", validateGitHubProposalForChat(proposal, binding))
        val site = AgentAction.GitHubWrite(
            "owner/repo", "index.html", "site", content = "<h1>hi</h1>"
        )
        assertNull(validateGitHubProposalForChat(site, binding))
    }

    @Test
    fun runSummaryPrefersConclusion() {
        assertEquals("success", GitHubRunInfo("completed", "success", "").summary)
        assertEquals("in_progress", GitHubRunInfo("in_progress", "", "").summary)
        assertEquals("unknown", GitHubRunInfo("", "null", "").summary)
    }
}
