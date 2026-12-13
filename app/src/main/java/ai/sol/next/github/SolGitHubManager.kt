/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Native GitHub Integration)
 */

package ai.sol.next.github

import ai.sol.next.BuildConfig

import ai.sol.next.core.net.SolSharedHttp
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class GitHubRepoSummary(
    val fullName: String,
    val description: String,
    val language: String,
    val stars: Int,
    val openIssues: Int,
    val isPrivate: Boolean,
    val defaultBranch: String,
    val htmlUrl: String,
)

data class GitHubIssueSummary(
    val number: Int,
    val title: String,
    val state: String,
    val author: String,
    val isPr: Boolean,
    val htmlUrl: String,
    val bodySnippet: String,
    val repoFullName: String = "",
)

data class GitHubUiState(
    val connected: Boolean = false,
    val username: String = "",
    val displayName: String = "",
    val publicRepos: Int = 0,
    val repos: List<GitHubRepoSummary> = emptyList(),
    val selectedRepo: String = "",
    val issues: List<GitHubIssueSummary> = emptyList(),
    val loading: Boolean = false,
    val statusMessage: String = "",
)

/**
 * Native GitHub REST v3 integration with Android KeyStore AES-256-GCM encrypted token storage.
 * Powers BOTH the interactive GitHub console AND voice/chat `github_hub` agent commands,
 * plus 1-tap handoff of any Issue/PR to the paired Desktop CLI coding agent!
 */
class SolGitHubManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(GitHubUiState())
    val state: StateFlow<GitHubUiState> = _state.asStateFlow()

    private val accountGen = AtomicLong(0L)
    private val issueLoadGen = AtomicLong(0L)
    private val authLock = Any()
    @Volatile private var cachedToken: String = ""

    /** Returns the user's locally encrypted GitHub token in-memory for private-repo OTA checks (never logged). */
    internal fun currentTokenForPrivateOta(): String = cachedToken.trim()

    init {
        val initGen = accountGen.incrementAndGet()
        scope.launch {
            val tok = unsealToken(prefs.getString(K_TOKEN_ENC, "").orEmpty())
            val user = prefs.getString(K_USERNAME, "").orEmpty()
            val name = prefs.getString(K_DISPLAY_NAME, "").orEmpty()
            val shouldRefresh = synchronized(authLock) {
                if (accountGen.get() != initGen) {
                    false
                } else {
                    cachedToken = tok
                    if (tok.isNotBlank()) {
                        _state.update { it.copy(connected = true, username = user, displayName = name) }
                    }
                    tok.isNotBlank()
                }
            }
            if (shouldRefresh) {
                refreshAccountAndRepos()
            }
        }
    }

    suspend fun connectWithToken(rawToken: String): Result<String> = withContext(Dispatchers.IO) {
        val tok = rawToken.trim()
        if (tok.length < 16) {
            return@withContext Result.failure(IllegalArgumentException("Token 过短，请粘贴有效的 GitHub Personal Access Token (ghp_ / github_pat_)"))
        }
        val gen = accountGen.incrementAndGet()
        _state.update { cur ->
            if (accountGen.get() == gen) cur.copy(loading = true, statusMessage = "正在验证 GitHub 身份…") else cur
        }
        val userObj = apiGetObject("https://api.github.com/user", tok)
        if (accountGen.get() != gen) {
            return@withContext Result.failure(IllegalStateException("账号状态已变更，本次验证已取消"))
        }
        if (userObj == null) {
            synchronized(authLock) {
                if (accountGen.get() == gen) {
                    _state.update { it.copy(loading = false, statusMessage = "连接失败，请检查 Token 权限或网络连接") }
                }
            }
            return@withContext Result.failure(IllegalStateException("GitHub 验证失败"))
        }
        val login = (userObj["login"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val name = (userObj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { login }
        val pubRepos = (userObj["public_repos"] as? JsonPrimitive)?.intOrNull ?: 0
        val sealed = sealToken(tok)
        val committed = synchronized(authLock) {
            if (accountGen.get() != gen) {
                false
            } else {
                issueLoadGen.incrementAndGet()
                cachedToken = tok
                prefs.edit()
                    .putString(K_TOKEN_ENC, sealed)
                    .putString(K_USERNAME, login)
                    .putString(K_DISPLAY_NAME, name)
                    .apply()
                _state.update {
                    it.copy(
                        connected = true,
                        username = login,
                        displayName = name,
                        publicRepos = pubRepos,
                        repos = emptyList(),
                        selectedRepo = "",
                        issues = emptyList(),
                        loading = false,
                        statusMessage = "已成功关联 GitHub：@$login",
                    )
                }
                true
            }
        }
        if (!committed) {
            return@withContext Result.failure(IllegalStateException("账号状态已变更，本次关联已取消"))
        }
        refreshAccountAndRepos()
        Result.success(login)
    }

    fun disconnect() {
        synchronized(authLock) {
            accountGen.incrementAndGet()
            issueLoadGen.incrementAndGet()
            cachedToken = ""
            prefs.edit().clear().apply()
            _state.value = GitHubUiState(statusMessage = "已断开 GitHub 关联")
        }
    }

    suspend fun refreshAccountAndRepos(): List<GitHubRepoSummary> =
        refreshAccountAndReposWithStatus().getOrElse { _state.value.repos }

    suspend fun refreshAccountAndReposWithStatus(): Result<List<GitHubRepoSummary>> = withContext(Dispatchers.IO) {
        val (gen, tok) = synchronized(authLock) { accountGen.get() to cachedToken }
        if (tok.isBlank()) {
            return@withContext Result.failure(IllegalStateException("尚未绑定 GitHub 账号"))
        }
        synchronized(authLock) {
            if (accountGen.get() == gen) {
                _state.update { it.copy(loading = true) }
            }
        }
        val arr = apiGetArray("https://api.github.com/user/repos?sort=updated&per_page=20&affiliation=owner,collaborator", tok)
        if (accountGen.get() != gen) {
            return@withContext Result.failure(IllegalStateException("账号状态已变更"))
        }
        if (arr == null) {
            synchronized(authLock) {
                if (accountGen.get() == gen) {
                    _state.update {
                        it.copy(
                            loading = false,
                            statusMessage = "同步仓库失败，请检查网络连接或 Token 权限" +
                                if (it.repos.isNotEmpty()) "（已保留上次列表）" else "",
                        )
                    }
                }
            }
            return@withContext Result.failure(IllegalStateException("同步仓库失败，请检查网络连接或 Token 权限"))
        }
        val repos = arr.mapNotNull { el -> (el as? JsonObject)?.let(::parseRepo) }
        val applied = synchronized(authLock) {
            if (accountGen.get() != gen) {
                false
            } else {
                _state.update {
                    val nextSelected = it.selectedRepo.takeIf { sel ->
                        sel.isNotBlank() && repos.any { r -> r.fullName == sel }
                    } ?: repos.firstOrNull()?.fullName.orEmpty()
                    it.copy(
                        repos = repos,
                        selectedRepo = nextSelected,
                        loading = false,
                        statusMessage = "已同步最新仓库动态（共 ${repos.size} 个）",
                    )
                }
                true
            }
        }
        if (!applied) {
            return@withContext Result.failure(IllegalStateException("账号状态已变更"))
        }
        Result.success(repos)
    }

    suspend fun loadRepoIssues(fullName: String): List<GitHubIssueSummary> =
        loadRepoIssuesWithStatus(fullName).getOrElse { _state.value.issues }

    suspend fun loadRepoIssuesWithStatus(fullName: String): Result<List<GitHubIssueSummary>> = withContext(Dispatchers.IO) {
        val clean = sanitizeValidRepo(fullName)
            ?: return@withContext Result.failure(IllegalArgumentException("仓库名格式无效"))
        val (accGen, tok) = synchronized(authLock) { accountGen.get() to cachedToken }
        val gen = issueLoadGen.incrementAndGet()
        val sameRepo = _state.value.selectedRepo == clean
        synchronized(authLock) {
            if (accountGen.get() == accGen && issueLoadGen.get() == gen) {
                _state.update {
                    it.copy(
                        selectedRepo = clean,
                        issues = if (it.selectedRepo == clean) it.issues else emptyList(),
                        loading = true,
                    )
                }
            }
        }
        val arr = apiGetArray("https://api.github.com/repos/$clean/issues?state=open&per_page=15", tok)
        if (accountGen.get() != accGen || issueLoadGen.get() != gen) {
            return@withContext Result.failure(IllegalStateException("请求已过期"))
        }
        if (arr == null) {
            synchronized(authLock) {
                if (accountGen.get() == accGen && issueLoadGen.get() == gen) {
                    _state.update { cur ->
                        if (cur.selectedRepo == clean) {
                            cur.copy(
                                loading = false,
                                statusMessage = "同步 $clean 动态失败，请检查网络连接或权限" +
                                    if (sameRepo && cur.issues.isNotEmpty()) "（已保留上次列表）" else "",
                            )
                        } else {
                            cur
                        }
                    }
                }
            }
            return@withContext Result.failure(IllegalStateException("拉取 $clean Issue/PR 失败，请检查网络连接或权限"))
        }
        val list = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            GitHubIssueSummary(
                number = (o["number"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null,
                title = (o["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                state = (o["state"] as? JsonPrimitive)?.contentOrNull ?: "open",
                author = (o["user"] as? JsonObject)?.get("login")?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty(),
                isPr = o.containsKey("pull_request"),
                htmlUrl = (o["html_url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                bodySnippet = (o["body"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(240),
                repoFullName = clean,
            )
        }
        synchronized(authLock) {
            if (accountGen.get() == accGen && issueLoadGen.get() == gen) {
                _state.update { cur ->
                    if (cur.selectedRepo == clean) {
                        cur.copy(issues = list, loading = false)
                    } else {
                        cur
                    }
                }
            }
        }
        Result.success(list)
    }

    /** Handles `github_hub` agent tool calls seamlessly from Voice & Chat! */
    suspend fun handleAgentToolCall(
        op: String,
        repo: String,
        title: String,
        body: String,
        number: Int?,
        query: String,
    ): String = withContext(Dispatchers.IO) {
        val tok = cachedToken
        when (op.lowercase()) {
            "me" -> {
                if (tok.isBlank()) return@withContext "尚未绑定 GitHub Token，请在「远程编程与 GitHub」中粘贴 Token 关联。"
                val u = apiGetObject("https://api.github.com/user", tok) ?: return@withContext "请求失败：无法读取 GitHub 账号信息"
                "GitHub 账号：@${(u["login"] as? JsonPrimitive)?.contentOrNull} (${(u["name"] as? JsonPrimitive)?.contentOrNull ?: ""}) · 公开仓库 ${(u["public_repos"] as? JsonPrimitive)?.intOrNull ?: 0} 个 · Followers ${(u["followers"] as? JsonPrimitive)?.intOrNull ?: 0}"
            }
            "list_repos" -> {
                if (tok.isBlank()) return@withContext "尚未绑定 GitHub 账号，请先在设置中关联。"
                val res = refreshAccountAndReposWithStatus()
                if (res.isFailure) return@withContext "请求失败：${res.exceptionOrNull()?.message ?: "无法同步仓库列表"}"
                val repos = res.getOrDefault(emptyList())
                if (repos.isEmpty()) "暂无仓库记录。"
                else repos.take(12).joinToString("\n") { r ->
                    "• ${r.fullName} [${if (r.isPrivate) "私有" else "公开"}] ★${r.stars} (${r.language.ifBlank { "-" }}) — ${r.description.take(50)}"
                }
            }
            "search_repos" -> {
                val q = URLEncoder.encode(query.ifBlank { repo }, "UTF-8")
                val obj = apiGetObject("https://api.github.com/search/repositories?q=$q&sort=stars&per_page=8", tok)
                    ?: return@withContext "请求失败：搜索 GitHub 失败"
                val items = (obj["items"] as? JsonArray).orEmpty()
                if (items.isEmpty()) "未找到相关 GitHub 仓库。"
                else items.take(8).mapNotNull { el -> (el as? JsonObject)?.let(::parseRepo) }.joinToString("\n") { r ->
                    "• ${r.fullName} ★${r.stars} (${r.language}) — ${r.description.take(60)}"
                }.ifBlank { "未找到相关 GitHub 仓库。" }
            }
            "repo_info" -> {
                val clean = sanitizeValidRepo(repo)
                    ?: return@withContext "ERROR: 仓库名格式无效，请提供合法的 owner/repo（仅允许字母、数字、._-）"
                val o = apiGetObject("https://api.github.com/repos/$clean", tok) ?: return@withContext "请求失败：未找到仓库 $clean"
                "仓库：${(o["full_name"] as? JsonPrimitive)?.contentOrNull}\n" +
                    "简介：${(o["description"] as? JsonPrimitive)?.contentOrNull ?: "无"}\n" +
                    "语言：${(o["language"] as? JsonPrimitive)?.contentOrNull ?: "-"} · ★${(o["stargazers_count"] as? JsonPrimitive)?.intOrNull ?: 0} · Forks ${(o["forks_count"] as? JsonPrimitive)?.intOrNull ?: 0} · Open Issues ${(o["open_issues_count"] as? JsonPrimitive)?.intOrNull ?: 0}\n" +
                    "默认分支：${(o["default_branch"] as? JsonPrimitive)?.contentOrNull ?: "main"}"
            }
            "list_issues", "list_prs" -> {
                val clean = sanitizeValidRepo(repo.trim().ifBlank { _state.value.selectedRepo })
                    ?: return@withContext "ERROR: 仓库名格式无效，请指定合法的 owner/repo"
                val res = loadRepoIssuesWithStatus(clean)
                if (res.isFailure) return@withContext "请求失败：${res.exceptionOrNull()?.message ?: "无法读取 $clean 的动态"}"
                val all = res.getOrDefault(emptyList())
                val filtered = if (op.lowercase() == "list_prs") all.filter { it.isPr } else all.filter { !it.isPr }
                if (filtered.isEmpty()) "$clean 当前没有打开的 ${if (op.lowercase() == "list_prs") "PR" else "Issue"}。"
                else filtered.take(10).joinToString("\n") { "• #${it.number} ${it.title} (@${it.author})" }
            }
            "create_issue" -> {
                if (tok.isBlank()) return@withContext "尚未绑定 GitHub 账号，无法创建 Issue。"
                val clean = sanitizeValidRepo(repo.trim().ifBlank { _state.value.selectedRepo })
                    ?: return@withContext "ERROR: 仓库名格式无效，需要合法的 owner/repo"
                if (title.isBlank()) return@withContext "ERROR: 需要 Issue 标题"
                val payload = buildJsonObject {
                    put("title", title)
                    if (body.isNotBlank()) put("body", body)
                }.toString()
                val created = apiPostObject("https://api.github.com/repos/$clean/issues", tok, payload)
                    ?: return@withContext "请求失败：创建 Issue 失败，请检查 Token 是否具备 repo 写权限"
                "✓ 已在 $clean 创建 Issue #${(created["number"] as? JsonPrimitive)?.intOrNull}：${(created["html_url"] as? JsonPrimitive)?.contentOrNull}"
            }
            "comment_issue" -> {
                if (tok.isBlank()) return@withContext "尚未绑定 GitHub 账号。"
                val clean = sanitizeValidRepo(repo.trim().ifBlank { _state.value.selectedRepo })
                    ?: return@withContext "ERROR: 仓库名格式无效，需要合法的 owner/repo"
                if (number == null || number <= 0 || body.isBlank()) return@withContext "ERROR: 需要有效的 Issue 编号与评论内容"
                val payload = buildJsonObject { put("body", body) }.toString()
                val res = apiPostObject("https://api.github.com/repos/$clean/issues/$number/comments", tok, payload)
                    ?: return@withContext "请求失败：发表评论失败"
                "✓ 已在 $clean #$number 发表评论：${(res["html_url"] as? JsonPrimitive)?.contentOrNull}"
            }
            "list_actions" -> {
                val clean = sanitizeValidRepo(repo.trim().ifBlank { _state.value.selectedRepo })
                    ?: return@withContext "ERROR: 仓库名格式无效，请指定合法的 owner/repo"
                val obj = apiGetObject("https://api.github.com/repos/$clean/actions/runs?per_page=6", tok)
                    ?: return@withContext "请求失败：无法读取 GitHub Actions"
                val runs = (obj["workflow_runs"] as? JsonArray).orEmpty()
                if (runs.isEmpty()) "$clean 暂无 Actions 运行记录。"
                else runs.take(6).mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val status = (o["conclusion"] as? JsonPrimitive)?.contentOrNull ?: (o["status"] as? JsonPrimitive)?.contentOrNull ?: "-"
                    "• ${(o["name"] as? JsonPrimitive)?.contentOrNull} [$status] — ${(o["display_title"] as? JsonPrimitive)?.contentOrNull}"
                }.joinToString("\n").ifBlank { "$clean 暂无 Actions 运行记录。" }
            }
            "latest_release" -> {
                val clean = sanitizeValidRepo(repo.trim().ifBlank { _state.value.selectedRepo })
                    ?: return@withContext "ERROR: 仓库名格式无效，请指定合法的 owner/repo"
                val o = apiGetObject("https://api.github.com/repos/$clean/releases/latest", tok)
                    ?: return@withContext "未找到 $clean 的正式 Release。"
                val tag = (o["tag_name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val assets = (o["assets"] as? JsonArray).orEmpty().mapNotNull { a ->
                    val ao = a as? JsonObject ?: return@mapNotNull null
                    val n = (ao["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val dl = (ao["browser_download_url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (n.isNotBlank() && dl.isNotBlank()) "• $n -> $dl" else null
                }
                "最新版本：$clean $tag\n" + if (assets.isNotEmpty()) "安装包/附件：\n${assets.take(6).joinToString("\n")}" else "无附带资产"
            }
            "notifications" -> {
                if (tok.isBlank()) return@withContext "尚未绑定 GitHub 账号。"
                val arr = apiGetArray("https://api.github.com/notifications?per_page=8", tok)
                    ?: return@withContext "请求失败：无法读取通知（需 notifications 权限）"
                if (arr.isEmpty()) "当前没有未读 GitHub 通知。"
                else arr.take(8).mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val r = (o["repository"] as? JsonObject)?.get("full_name")?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty()
                    val t = (o["subject"] as? JsonObject)?.get("title")?.let { it as? JsonPrimitive }?.contentOrNull.orEmpty()
                    "• [$r] $t"
                }.joinToString("\n").ifBlank { "当前没有未读 GitHub 通知。" }
            }
            else -> "不支持的 github_hub 操作：$op"
        }
    }

    private fun parseRepo(o: JsonObject): GitHubRepoSummary? {
        val full = (o["full_name"] as? JsonPrimitive)?.contentOrNull ?: return null
        return GitHubRepoSummary(
            fullName = full,
            description = (o["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            language = (o["language"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            stars = (o["stargazers_count"] as? JsonPrimitive)?.intOrNull ?: 0,
            openIssues = (o["open_issues_count"] as? JsonPrimitive)?.intOrNull ?: 0,
            isPrivate = (o["private"] as? JsonPrimitive)?.booleanOrNull == true,
            defaultBranch = (o["default_branch"] as? JsonPrimitive)?.contentOrNull ?: "main",
            htmlUrl = (o["html_url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }

    private fun buildReq(url: String, token: String): Request.Builder {
        val b = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "SolNext-Android/${BuildConfig.VERSION_NAME}")
        if (token.isNotBlank()) b.header("Authorization", "Bearer $token")
        return b
    }

    private fun apiGetObject(url: String, token: String): JsonObject? = runCatching {
        client.newCall(buildReq(url, token).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
        }
    }.getOrNull()

    private fun apiGetArray(url: String, token: String): JsonArray? = runCatching {
        client.newCall(buildReq(url, token).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonArray
        }
    }.getOrNull()

    private fun apiPostObject(url: String, token: String, bodyJson: String): JsonObject? = runCatching {
        val req = buildReq(url, token).post(bodyJson.toRequestBody(JSON_MEDIA)).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
        }
    }.getOrNull()

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun sealToken(plain: String): String = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        "${Base64.encodeToString(c.iv, Base64.NO_WRAP)}.${Base64.encodeToString(ct, Base64.NO_WRAP)}"
    }.getOrDefault("")

    private fun unsealToken(sealed: String): String = runCatching {
        val p = sealed.split('.')
        if (p.size != 2) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)))
        String(c.doFinal(Base64.decode(p[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrDefault("")

    private fun sanitizeValidRepo(raw: String): String? {
        val clean = raw.trim()
        if (!VALID_REPO_REGEX.matches(clean)) return null
        val parts = clean.split('/')
        if (parts.size != 2) return null
        if (parts.any { it == "." || it == ".." || it.contains("..") }) return null
        return clean
    }

    private companion object {
        const val PREFS = "sol_github_hub_v1"
        const val K_TOKEN_ENC = "pat_enc"
        const val K_USERNAME = "gh_user"
        const val K_DISPLAY_NAME = "gh_name"
        const val KEY_ALIAS = "sol_next_github_pat_aes_v1"
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val VALID_REPO_REGEX = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
    }
}
