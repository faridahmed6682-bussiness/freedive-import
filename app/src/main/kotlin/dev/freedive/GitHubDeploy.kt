package dev.freedive

// Built-in, reviewed GitHub Actions templates. The model never writes workflow
// files itself: a workflow is code execution, so only these fixed templates
// can be pushed, and only after the user approves in MCP Hub.
internal const val PAGES_WORKFLOW_FILE = "pages.yml"
internal const val PAGES_WORKFLOW_PATH = ".github/workflows/pages.yml"
internal const val ANDROID_WORKFLOW_FILE = "android-build.yml"
internal const val ANDROID_WORKFLOW_PATH = ".github/workflows/android-build.yml"

internal fun isGitHubWorkflowPath(path: String): Boolean {
    val clean = path.trim().lowercase()
    return clean.startsWith(".github/workflows/") &&
        (clean.endsWith(".yml") || clean.endsWith(".yaml"))
}

// Paths a chat proposal may never write: CI/composite actions, submodules
// and Pages custom-domain hijack are code-execution or publishing levers.
internal fun isGitHubChatRefusedPath(path: String): Boolean {
    val clean = path.trim().lowercase()
    return clean == ".github" || clean.startsWith(".github/") ||
        clean == ".gitmodules" || clean == "cname"
}

// Static website -> GitHub Pages. No secrets, least-privilege permissions,
// pinned major versions of the official actions only.
internal fun pagesWorkflowYaml(branch: String): String? {
    if (!isValidGitHubBranch(branch)) return null
    return """
        name: Deploy website to GitHub Pages
        on:
          workflow_dispatch:
        permissions:
          contents: read
          pages: write
          id-token: write
        concurrency:
          group: pages
          cancel-in-progress: false
        jobs:
          deploy:
            runs-on: ubuntu-latest
            environment:
              name: github-pages
              url: ${'$'}{{ steps.deployment.outputs.page_url }}
            steps:
              - uses: actions/checkout@v4
              - uses: actions/configure-pages@v5
              - uses: actions/upload-pages-artifact@v3
                with:
                  path: .
              - id: deployment
                uses: actions/deploy-pages@v4
    """.trimIndent() + "\n"
}

// Android app -> debug APK artifact. Requires a Gradle Android project
// (gradlew) already in the repository; it never signs or releases.
internal fun androidBuildWorkflowYaml(branch: String): String? {
    if (!isValidGitHubBranch(branch)) return null
    return """
        name: Build Android APK
        on:
          workflow_dispatch:
        permissions:
          contents: read
        jobs:
          build:
            runs-on: ubuntu-latest
            steps:
              - uses: actions/checkout@v4
              - uses: actions/setup-java@v4
                with:
                  distribution: temurin
                  java-version: "17"
              - name: Build debug APK
                run: chmod +x gradlew && ./gradlew assembleDebug --no-daemon
              - uses: actions/upload-artifact@v4
                with:
                  name: app-debug-apk
                  path: "**/build/outputs/apk/debug/*.apk"
                  if-no-files-found: error
    """.trimIndent() + "\n"
}

// Expected public Pages URL for a project site. The API response is the
// authority; this is only a preview shown before Pages is enabled.
internal fun expectedPagesUrl(ownerRepo: String): String? {
    if (!isValidGitHubRepo(ownerRepo)) return null
    val (owner, repo) = ownerRepo.trim().split('/', limit = 2)
    return if (repo.equals("$owner.github.io", ignoreCase = true)) {
        "https://${owner.lowercase()}.github.io/"
    } else {
        "https://${owner.lowercase()}.github.io/$repo/"
    }
}

internal data class GitHubPagesInfo(val htmlUrl: String, val status: String)

internal data class GitHubRunInfo(
    val status: String,
    val conclusion: String,
    val htmlUrl: String
) {
    val summary: String
        get() = when {
            conclusion.isNotBlank() && conclusion != "null" -> conclusion
            status.isNotBlank() -> status
            else -> "unknown"
        }
}
