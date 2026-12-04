/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.social

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
import ai.sol.next.personal.SolLocalCipher
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * **Sol Open-Source Plugin Plaza + Mature X-Style Global Square + Phone-to-Phone Tap-to-Befriend Store**.
 *
 * Bridges:
 *  - Persisted local social identity (`uid`, `displayName`, `@handle`, `bio`), mutual friends, blocked UIDs,
 *    and locally preserved like/repost state
 *  - Live X-style Global Square feed authenticated with active Bearer token (`app.auth.sessionToken()`)
 *  - Live Open-Source Plugin Plaza catalog (VPS + GitHub Raw + offline curated plugins)
 *  - Real Phone-to-Phone "碰一碰交友" via **Nearby BLE (`0000501A`) + NFC NDEF Read + QR / Deep-Link (`solnext://friend?...`)**!
 */
class SolSocialAndPlazaStore(private val app: SolNextApp) {

    @Serializable
    data class LocalSocialProfile(
        val uid: String,
        val displayName: String,
        val handle: String,
        val bio: String = "用 Sol Next 探索 AI 与开源插件 ✨",
        val featuredPluginId: String = "",
        val featuredPluginName: String = "",
    )

    @Serializable
    private data class PersistedSocialState(
        val profile: LocalSocialProfile,
        val friends: List<SolSocialSquareClient.BumpFriendCard> = emptyList(),
        val followingUids: Set<String> = emptySet(),
        val blockedUids: Set<String> = emptySet(),
        val localPosts: List<SolSocialSquareClient.SocialPost> = emptyList(),
        val likedPostIds: Set<String> = emptySet(),
        val repostedPostIds: Set<String> = emptySet(),
    )

    data class NearbyPeer(
        val uid: String,
        val displayName: String,
        val handle: String,
        val rssi: Int,
        val discoveredAtMs: Long = System.currentTimeMillis(),
    )

    data class UiState(
        val profile: LocalSocialProfile,
        val plazaPlugins: List<SolPluginPlazaSpec.SolPluginManifest> = SolPluginPlazaSpec.STARTER_PLUGINS,
        val plazaLoading: Boolean = false,
        val feedPosts: List<SolSocialSquareClient.SocialPost> = emptyList(),
        val feedLoading: Boolean = false,
        val activeFeedTab: String = "for_you", // for_you | following | plugins | friends
        val friends: List<SolSocialSquareClient.BumpFriendCard> = emptyList(),
        val followingUids: Set<String> = emptySet(),
        val blockedUids: Set<String> = emptySet(),
        val likedPostIds: Set<String> = emptySet(),
        val repostedPostIds: Set<String> = emptySet(),
        val bumpRadarActive: Boolean = false,
        val nfcHardwareSupported: Boolean = false,
        val nfcEnabled: Boolean = false,
        val bleAdvertising: Boolean = false,
        val bleScanning: Boolean = false,
        val nearbyPeers: List<NearbyPeer> = emptyList(),
        val lastBumpBanner: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val storeFile = File(File(app.filesDir, "social"), "sol_social_plaza_v1.json")
    private val lock = Any()
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SolSocialPlazaPersist").apply { isDaemon = true }
    }
    private val pendingPersist = AtomicReference<PersistedSocialState?>(null)
    private val feedRequestSeq = AtomicLong(0L)

    private val persistedInit = loadPersisted()
    @Volatile
    private var cachedLocalPosts: List<SolSocialSquareClient.SocialPost> = persistedInit.localPosts

    private val _state = MutableStateFlow(
        UiState(
            profile = persistedInit.profile,
            feedPosts = mergePosts(
                local = persistedInit.localPosts,
                remote = emptyList(),
                blocked = persistedInit.blockedUids,
                following = persistedInit.followingUids,
                likedIds = persistedInit.likedPostIds,
                repostedIds = persistedInit.repostedPostIds,
            ),
            friends = persistedInit.friends.filterNot { isLegacyStarterFakeFriend(it) },
            followingUids = persistedInit.followingUids,
            blockedUids = persistedInit.blockedUids,
            likedPostIds = persistedInit.likedPostIds,
            repostedPostIds = persistedInit.repostedPostIds,
            nfcHardwareSupported = runCatching { NfcAdapter.getDefaultAdapter(app) != null }.getOrDefault(false),
            nfcEnabled = runCatching { NfcAdapter.getDefaultAdapter(app)?.isEnabled == true }.getOrDefault(false),
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val solApiHost: String by lazy {
        SolSocialSquareClient.DEFAULT_SOCIAL_API_BASE.toHttpUrlOrNull()?.host.orEmpty()
    }

    private val communityHttpBase: OkHttpClient by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                // Strictly scope Authorization Bearer token to the official Sol HTTPS API host ONLY
                // (never leak session credentials to raw.githubusercontent.com or any third-party host!).
                val isSolApiHost = solApiHost.isNotEmpty() &&
                    req.url.scheme.equals("https", ignoreCase = true) &&
                    req.url.host.equals(solApiHost, ignoreCase = true)
                val token = if (isSolApiHost) app.auth.sessionToken().trim() else ""
                val authed = if (token.isNotBlank() && req.header("Authorization") == null) {
                    req.newBuilder().header("Authorization", "Bearer $token").build()
                } else {
                    req
                }
                chain.proceed(authed)
            }
            .build()
    }

    init {
        syncIdentityFromAccount()
        app.appScope.launch(Dispatchers.Default) {
            app.auth.account.collect { acc ->
                if (acc != null) {
                    syncIdentityFromAccount()
                }
            }
        }
    }

    private var bleAdvertiseCallback: AdvertiseCallback? = null
    private var bleScanCallback: ScanCallback? = null

    private fun effectiveViewerUid(): String {
        val authUid = runCatching { app.auth.account.value?.uid?.trim().orEmpty() }.getOrDefault("")
        if (authUid.isNotBlank()) {
            if (_state.value.profile.uid != authUid) {
                syncIdentityFromAccount()
            }
            return authUid
        }
        return _state.value.profile.uid
    }

    fun syncIdentityFromAccount() {
        val acc = runCatching { app.auth.account.value }.getOrNull() ?: return
        val accUid = acc.uid.trim()
        val accName = acc.displayName.trim()
        var changed = false
        _state.update { cur ->
            val p = cur.profile
            val nextUid = if (accUid.isNotBlank()) accUid else p.uid
            val nextName = if (p.displayName.startsWith("Sol 探索者") && accName.isNotBlank()) {
                accName.take(24)
            } else {
                p.displayName
            }
            if (nextUid != p.uid || nextName != p.displayName) {
                changed = true
                cur.copy(profile = p.copy(uid = nextUid, displayName = nextName))
            } else {
                cur
            }
        }
        if (changed) {
            savePersisted()
        }
    }

    fun updateProfile(
        displayName: String,
        handle: String,
        bio: String,
        featuredPluginId: String = "",
        featuredPluginName: String = "",
    ) {
        _state.update { cur ->
            val cleanName = displayName.trim().ifBlank { cur.profile.displayName }.take(24)
            val cleanHandle = SolSocialSquareClient.normalizeHandle(handle.ifBlank { cur.profile.handle })
            val cleanBio = bio.trim().take(120)
            val nextProf = cur.profile.copy(
                displayName = cleanName,
                handle = cleanHandle,
                bio = cleanBio,
                featuredPluginId = featuredPluginId.ifBlank { cur.profile.featuredPluginId },
                featuredPluginName = featuredPluginName.ifBlank { cur.profile.featuredPluginName },
            )
            cur.copy(profile = nextProf)
        }
        savePersisted()
    }

    fun buildMyBumpCard(): SolSocialSquareClient.BumpFriendCard {
        val uid = effectiveViewerUid()
        val p = _state.value.profile
        val topPlugin = app.universalPlugins.installedPlazaPlugins().firstOrNull()
        return SolSocialSquareClient.BumpFriendCard(
            uid = uid,
            displayName = p.displayName,
            handle = p.handle,
            bio = p.bio,
            featuredPluginId = p.featuredPluginId.ifBlank { topPlugin?.id.orEmpty() },
            featuredPluginName = p.featuredPluginName.ifBlank { topPlugin?.name.orEmpty() },
            via = "bump",
        )
    }

    fun buildMyBumpUri(): String = SolSocialSquareClient.buildBumpFriendUri(buildMyBumpCard())

    fun clearLastBumpBanner() {
        _state.update { it.copy(lastBumpBanner = null) }
    }

    suspend fun refreshPluginPlaza(query: String = "", category: String = "all") {
        _state.update { it.copy(plazaLoading = true) }
        try {
            val fetched = SolPluginPlazaSpec.fetchPlazaCatalog(client = communityHttpBase)
            _state.update { cur ->
                cur.copy(plazaPlugins = fetched)
            }
        } finally {
            _state.update { it.copy(plazaLoading = false) }
        }
    }

    suspend fun submitPluginToPlaza(manifest: SolPluginPlazaSpec.SolPluginManifest): SolPluginPlazaSpec.SubmitResult {
        val res = SolPluginPlazaSpec.submitPluginToPlaza(
            manifest = manifest,
            client = communityHttpBase,
        )
        val savedPlugin = res.plugin
        if (res.ok && savedPlugin != null) {
            _state.update { cur ->
                val merged = listOf(savedPlugin) + cur.plazaPlugins.filterNot { it.id == savedPlugin.id }
                cur.copy(plazaPlugins = merged)
            }
        }
        return res
    }

    suspend fun refreshFeed(tab: String = _state.value.activeFeedTab, query: String = "") {
        val reqId = feedRequestSeq.incrementAndGet()
        _state.update { it.copy(activeFeedTab = tab, feedLoading = true) }
        try {
            val viewerUid = effectiveViewerUid()
            val remoteRes = SolSocialSquareClient.fetchFeed(
                tab = tab,
                viewerUid = viewerUid,
                client = communityHttpBase,
            )
            // Discard stale response if user switched tabs while request was in flight!
            if (feedRequestSeq.get() != reqId) return
            val st = _state.value
            val localForTab = filterLocalPostsForTab(
                posts = cachedLocalPosts,
                tab = tab,
                following = st.followingUids,
                friends = st.friends.map { it.uid }.toSet(),
                myUid = viewerUid,
            )
            // When server returns real data (remoteRes.ok), NEVER fabricate fake starter posts or counts!
            val remotePosts = if (remoteRes.ok) {
                remoteRes.data.orEmpty()
            } else if (tab == "for_you" && localForTab.isEmpty()) {
                SolSocialSquareClient.starterCommunityPosts()
            } else {
                emptyList()
            }
            val merged = mergePosts(
                local = localForTab,
                remote = remotePosts,
                blocked = st.blockedUids,
                following = st.followingUids,
                likedIds = st.likedPostIds,
                repostedIds = st.repostedPostIds,
            )
            if (feedRequestSeq.get() == reqId) {
                _state.update { cur -> cur.copy(feedPosts = merged) }
            }
        } finally {
            if (feedRequestSeq.get() == reqId) {
                _state.update { it.copy(feedLoading = false) }
            }
        }
    }

    suspend fun publishPost(
        content: String,
        parentPostId: String = "",
        attachedPlugin: SolPluginPlazaSpec.SolPluginManifest? = null,
    ): SolSocialSquareClient.ActionResult<SolSocialSquareClient.SocialPost> {
        val viewerUid = effectiveViewerUid()
        val prof = _state.value.profile
        val summary = attachedPlugin?.let {
            SolSocialSquareClient.AttachedPluginSummary(
                id = it.id,
                name = it.name,
                tagline = it.tagline,
                version = it.version,
                brandId = it.brandId,
                iconEmoji = it.iconEmoji,
            )
        }
        val res = SolSocialSquareClient.publishPost(
            authorUid = viewerUid,
            authorName = prof.displayName,
            authorHandle = prof.handle,
            authorBio = prof.bio,
            content = content,
            parentPostId = parentPostId,
            pluginCard = summary,
            client = communityHttpBase,
        )
        // Strictly reject HTTP 4xx/5xx or failed publishes from entering the feed or local store!
        if (!res.ok) return res
        val post = res.data ?: return res
        _state.update { cur ->
            val withReplyBump = cur.feedPosts.map { existing ->
                if (parentPostId.isNotBlank() && existing.id == parentPostId) {
                    existing.copy(replyCount = existing.replyCount + 1)
                } else {
                    existing
                }
            }
            val nextFeed = if (parentPostId.isBlank()) {
                listOf(post) + withReplyBump.filterNot { it.id == post.id }
            } else {
                withReplyBump
            }
            cur.copy(feedPosts = nextFeed)
        }
        if (parentPostId.isBlank()) {
            savePersisted(extraLocalPost = post)
        }
        return res
    }

    suspend fun toggleLike(postId: String) {
        val viewerUid = effectiveViewerUid()
        var prevLiked = false
        var willLike = true
        _state.update { cur ->
            prevLiked = postId in cur.likedPostIds || cur.feedPosts.firstOrNull { it.id == postId }?.likedByMe == true
            willLike = !prevLiked
            val nextLikedIds = if (willLike) cur.likedPostIds + postId else cur.likedPostIds - postId
            cur.copy(
                likedPostIds = nextLikedIds,
                feedPosts = cur.feedPosts.map { p ->
                    if (p.id == postId) {
                        p.copy(likedByMe = willLike, likeCount = (p.likeCount + if (willLike) 1 else -1).coerceAtLeast(0))
                    } else p
                },
            )
        }
        val ok = SolSocialSquareClient.togglePostAction(
            postId = postId,
            action = "like",
            viewerUid = viewerUid,
            client = communityHttpBase,
        )
        if (!ok) {
            // Rollback optimistic local mutation on remote failure!
            _state.update { cur ->
                val restoredIds = if (prevLiked) cur.likedPostIds + postId else cur.likedPostIds - postId
                cur.copy(
                    likedPostIds = restoredIds,
                    feedPosts = cur.feedPosts.map { p ->
                        if (p.id == postId) {
                            p.copy(likedByMe = prevLiked, likeCount = (p.likeCount + if (prevLiked) 1 else -1).coerceAtLeast(0))
                        } else p
                    },
                )
            }
            return
        }
        savePersisted()
    }

    suspend fun toggleRepost(postId: String) {
        val viewerUid = effectiveViewerUid()
        var prevReposted = false
        var willRepost = true
        _state.update { cur ->
            prevReposted = postId in cur.repostedPostIds || cur.feedPosts.firstOrNull { it.id == postId }?.repostedByMe == true
            willRepost = !prevReposted
            val nextRepostIds = if (willRepost) cur.repostedPostIds + postId else cur.repostedPostIds - postId
            cur.copy(
                repostedPostIds = nextRepostIds,
                feedPosts = cur.feedPosts.map { p ->
                    if (p.id == postId) {
                        p.copy(repostedByMe = willRepost, repostCount = (p.repostCount + if (willRepost) 1 else -1).coerceAtLeast(0))
                    } else p
                },
            )
        }
        val ok = SolSocialSquareClient.togglePostAction(
            postId = postId,
            action = "repost",
            viewerUid = viewerUid,
            client = communityHttpBase,
        )
        if (!ok) {
            // Rollback optimistic local mutation on remote failure!
            _state.update { cur ->
                val restoredIds = if (prevReposted) cur.repostedPostIds + postId else cur.repostedPostIds - postId
                cur.copy(
                    repostedPostIds = restoredIds,
                    feedPosts = cur.feedPosts.map { p ->
                        if (p.id == postId) {
                            p.copy(repostedByMe = prevReposted, repostCount = (p.repostCount + if (prevReposted) 1 else -1).coerceAtLeast(0))
                        } else p
                    },
                )
            }
            return
        }
        savePersisted()
    }

    suspend fun toggleFollow(targetUid: String) {
        val myUid = effectiveViewerUid()
        if (targetUid.isBlank() || targetUid == myUid) return
        var wasFollowing = false
        var willFollow = true
        _state.update { cur ->
            wasFollowing = targetUid in cur.followingUids
            willFollow = !wasFollowing
            val nextSet = if (willFollow) cur.followingUids + targetUid else cur.followingUids - targetUid
            cur.copy(
                followingUids = nextSet,
                feedPosts = cur.feedPosts.map { p ->
                    if (p.authorUid == targetUid) p.copy(followingAuthor = willFollow) else p
                },
            )
        }
        val ok = SolSocialSquareClient.toggleFollow(
            viewerUid = myUid,
            targetUid = targetUid,
            client = communityHttpBase,
            follow = willFollow,
        )
        if (!ok) {
            // Rollback optimistic local mutation on remote failure!
            _state.update { cur ->
                val restoredSet = if (wasFollowing) cur.followingUids + targetUid else cur.followingUids - targetUid
                cur.copy(
                    followingUids = restoredSet,
                    feedPosts = cur.feedPosts.map { p ->
                        if (p.authorUid == targetUid) p.copy(followingAuthor = wasFollowing) else p
                    },
                )
            }
            return
        }
        savePersisted()
    }

    fun blockUser(targetUid: String) {
        if (targetUid.isBlank() || targetUid == effectiveViewerUid()) return
        _state.update { cur ->
            val nextBlocked = cur.blockedUids + targetUid
            cur.copy(
                blockedUids = nextBlocked,
                feedPosts = cur.feedPosts.filterNot { it.authorUid in nextBlocked },
            )
        }
        savePersisted()
    }

    suspend fun reportPost(postId: String, reason: String = "spam"): Boolean =
        SolSocialSquareClient.reportPost(
            postId = postId,
            reporterUid = effectiveViewerUid(),
            reason = reason,
            client = communityHttpBase,
        )

    /** Handles incoming `solnext://friend?...` from NFC tag read, Nearby BLE discovery, QR scan, or share link! */
    fun handleIncomingFriendUri(rawUri: String, via: String = "bump"): SolSocialSquareClient.BumpFriendCard? {
        val parsed = SolSocialSquareClient.parseBumpFriendUri(rawUri, via = via) ?: return null
        val myUid = effectiveViewerUid()
        if (isSameSocialUid(parsed.uid, myUid)) {
            _state.update { it.copy(lastBumpBanner = "这是你自己的名片哦，请碰一碰或扫描好友的手机 ✨") }
            return null
        }
        _state.update { cur ->
            val nextFriends = listOf(parsed) + cur.friends.filterNot { it.uid == parsed.uid }
            val nextFollowing = cur.followingUids + parsed.uid
            cur.copy(
                friends = nextFriends,
                followingUids = nextFollowing,
                lastBumpBanner = "🎉 碰一碰交友成功！已与「${parsed.displayName}」(${parsed.handle}) 互为好友",
            )
        }
        savePersisted()
        app.appScope.launch(Dispatchers.IO) {
            SolSocialSquareClient.syncBumpFriend(buildMyBumpCard(), parsed, client = communityHttpBase)
        }
        return parsed
    }

    /** Adds a peer discovered over Nearby BLE directly as a mutual bump friend. */
    fun befriendNearbyPeer(peer: NearbyPeer): SolSocialSquareClient.BumpFriendCard {
        val card = SolSocialSquareClient.BumpFriendCard(
            uid = peer.uid,
            displayName = peer.displayName,
            handle = peer.handle,
            via = "ble",
            metAtMs = System.currentTimeMillis(),
            mutual = true,
        )
        _state.update { cur ->
            val nextFriends = listOf(card) + cur.friends.filterNot { it.uid == card.uid }
            val nextFollowing = cur.followingUids + card.uid
            cur.copy(
                friends = nextFriends,
                followingUids = nextFollowing,
                lastBumpBanner = "🎉 碰一碰交友成功！已与附近「${card.displayName}」互为好友",
            )
        }
        savePersisted()
        app.appScope.launch(Dispatchers.IO) {
            SolSocialSquareClient.syncBumpFriend(buildMyBumpCard(), card, client = communityHttpBase)
        }
        return card
    }

    /** Starts Nearby BLE Bump-to-Befriend Advertising & Scanning (strictly guarded by runtime permissions!). */
    @SuppressLint("MissingPermission")
    fun startBumpRadar(): Pair<Boolean, String> {
        // Always stop any prior BLE callbacks cleanly before starting a fresh radar session.
        stopBumpRadar()

        val nfcAdapter = runCatching { NfcAdapter.getDefaultAdapter(app) }.getOrNull()
        val nfcSupported = nfcAdapter != null
        val nfcOn = nfcAdapter?.isEnabled == true
        _state.update {
            it.copy(
                bumpRadarActive = true,
                nfcHardwareSupported = nfcSupported,
                nfcEnabled = nfcOn,
                nearbyPeers = emptyList(),
            )
        }
        val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            return true to "二维码 / 分享链接交友已就绪（开启蓝牙后可自动感应附近 Sol 伙伴）"
        }
        val canAdvertise = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_ADMIN) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
        }
        val canScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

        var advStarted = false
        var scanStarted = false
        val serviceUuid = ParcelUuid(SOL_BUMP_BLE_UUID)

        if (canAdvertise) {
            runCatching {
                val advertiser = adapter.bluetoothLeAdvertiser ?: return@runCatching
                val myUid = effectiveViewerUid()
                val p = _state.value.profile
                val payload = encodeBleBumpPayload(myUid, p.displayName)
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(false)
                    .build()
                val data = AdvertiseData.Builder()
                    .addServiceUuid(serviceUuid)
                    .addServiceData(serviceUuid, payload)
                    .setIncludeDeviceName(false)
                    .build()
                val cb = object : AdvertiseCallback() {
                    override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                        _state.update { it.copy(bleAdvertising = true) }
                    }

                    override fun onStartFailure(errorCode: Int) {
                        _state.update {
                            it.copy(
                                bleAdvertising = false,
                                lastBumpBanner = "蓝牙广播启动失败（错误码 $errorCode），仍可扫描附近伙伴或使用二维码互加",
                            )
                        }
                    }
                }
                bleAdvertiseCallback = cb
                advertiser.startAdvertising(settings, data, cb)
                advStarted = true
            }
        }

        if (canScan) {
            runCatching {
                val scanner = adapter.bluetoothLeScanner ?: return@runCatching
                val filter = ScanFilter.Builder().setServiceUuid(serviceUuid).build()
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult?) {
                        val rec = result?.scanRecord ?: return
                        val rawBytes = rec.getServiceData(serviceUuid) ?: return
                        val decodedPeer = decodeBleBumpPayload(rawBytes) ?: return
                        val (peerUid, peerHandle, peerName) = decodedPeer
                        val myUid = effectiveViewerUid()
                        if (isSameSocialUid(peerUid, myUid)) return
                        val now = System.currentTimeMillis()
                        val peer = NearbyPeer(
                            uid = peerUid,
                            displayName = peerName,
                            handle = peerHandle,
                            rssi = result.rssi,
                            discoveredAtMs = now,
                        )
                        _state.update { cur ->
                            val freshOthers = cur.nearbyPeers.filter {
                                it.uid != peer.uid && (now - it.discoveredAtMs) <= NEARBY_PEER_TTL_MS
                            }
                            cur.copy(nearbyPeers = (listOf(peer) + freshOthers).take(12))
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        _state.update {
                            it.copy(
                                bleScanning = false,
                                lastBumpBanner = "蓝牙近场扫描启动失败（错误码 $errorCode），请检查蓝牙或定位权限",
                            )
                        }
                    }
                }
                bleScanCallback = cb
                scanner.startScan(listOf(filter), settings, cb)
                scanStarted = true
                _state.update { it.copy(bleScanning = true) }
            }
        }

        // Honest status reporting: never claim phone-to-phone NFC HCE dual-channel is active when HCE is not active!
        val status = when {
            advStarted && scanStarted -> "✓ 蓝牙近场雷达已启动，靠近另一台开启雷达的 Sol 手机即可自动发现并互加好友（也支持二维码扫码加友）"
            scanStarted -> "✓ 蓝牙近场扫描已启动（本机暂未开启广播，可发现附近 Sol 伙伴或通过二维码互加）"
            advStarted -> "✓ 蓝牙近场广播已启动（缺少扫描/定位权限，授予权限后即可双向自动感应）"
            else -> "✓ 交友名片二维码已就绪（授予附近蓝牙/定位权限即可开启蓝牙近场自动感应）"
        }
        return true to status
    }

    @SuppressLint("MissingPermission")
    fun stopBumpRadar() {
        val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        bleAdvertiseCallback?.let { cb ->
            runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(cb) }
        }
        bleScanCallback?.let { cb ->
            runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
        }
        bleAdvertiseCallback = null
        bleScanCallback = null
        _state.update {
            it.copy(
                bumpRadarActive = false,
                bleAdvertising = false,
                bleScanning = false,
                nearbyPeers = emptyList(),
            )
        }
    }

    private fun filterLocalPostsForTab(
        posts: List<SolSocialSquareClient.SocialPost>,
        tab: String,
        following: Set<String>,
        friends: Set<String>,
        myUid: String,
    ): List<SolSocialSquareClient.SocialPost> = posts.filter { post ->
        if (post.parentPostId.isNotBlank()) return@filter false
        when (tab) {
            "plugins" -> post.pluginCard != null
            "following" -> post.authorUid == myUid || post.authorUid in following
            "friends" -> post.authorUid == myUid || post.authorUid in friends
            else -> true
        }
    }

    private fun mergePosts(
        local: List<SolSocialSquareClient.SocialPost>,
        remote: List<SolSocialSquareClient.SocialPost>,
        blocked: Set<String>,
        following: Set<String>,
        likedIds: Set<String>,
        repostedIds: Set<String>,
    ): List<SolSocialSquareClient.SocialPost> {
        val seen = LinkedHashMap<String, SolSocialSquareClient.SocialPost>()
        // Remote server wins for matching post IDs so fresh counts/edits are never overwritten by stale local cache!
        remote.forEach { post ->
            if (post.authorUid !in blocked && post.parentPostId.isBlank()) {
                seen[post.id] = post.copy(
                    likedByMe = post.likedByMe || post.id in likedIds,
                    repostedByMe = post.repostedByMe || post.id in repostedIds,
                    followingAuthor = post.authorUid in following || post.followingAuthor,
                )
            }
        }
        local.forEach { post ->
            if (post.authorUid !in blocked && post.parentPostId.isBlank() && !seen.containsKey(post.id)) {
                seen[post.id] = post.copy(
                    likedByMe = post.likedByMe || post.id in likedIds,
                    repostedByMe = post.repostedByMe || post.id in repostedIds,
                    followingAuthor = post.authorUid in following || post.followingAuthor,
                )
            }
        }
        return seen.values.sortedByDescending { it.createdAtMs }
    }

    private fun savePersisted(extraLocalPost: SolSocialSquareClient.SocialPost? = null) {
        val snap = synchronized(lock) {
            val nextLocal = if (extraLocalPost != null) {
                (listOf(extraLocalPost) + cachedLocalPosts.filterNot { it.id == extraLocalPost.id }).take(40)
            } else {
                cachedLocalPosts
            }
            cachedLocalPosts = nextLocal
            val cur = _state.value
            PersistedSocialState(
                profile = cur.profile,
                friends = cur.friends.take(200),
                followingUids = cur.followingUids,
                blockedUids = cur.blockedUids,
                localPosts = nextLocal,
                likedPostIds = cur.likedPostIds.take(500).toSet(),
                repostedPostIds = cur.repostedPostIds.take(500).toSet(),
            )
        }
        pendingPersist.set(snap)
        runCatching {
            persistExecutor.execute {
                val latest = pendingPersist.getAndSet(null) ?: return@execute
                runCatching {
                    val bytes = json.encodeToString(latest).toByteArray(Charsets.UTF_8)
                    SolLocalCipher.writeBytesAtomically(storeFile, bytes)
                }
            }
        }
    }

    private fun loadPersisted(): PersistedSocialState = runCatching {
        if (storeFile.exists()) {
            json.decodeFromString<PersistedSocialState>(storeFile.readText(Charsets.UTF_8))
        } else {
            defaultPersisted()
        }
    }.getOrElse { defaultPersisted() }

    private fun defaultPersisted(): PersistedSocialState {
        val uid = "sol_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val shortTag = uid.takeLast(5)
        return PersistedSocialState(
            profile = LocalSocialProfile(
                uid = uid,
                displayName = "Sol 探索者 $shortTag",
                handle = "@sol_$shortTag",
            ),
            friends = emptyList(),
        )
    }

    companion object {
        val SOL_BUMP_BLE_UUID: UUID = UUID.fromString("0000501A-0000-1000-8000-00805F9B34FB")
        private const val BLE_PAYLOAD_MAX_BYTES = 20
        private const val NEARBY_PEER_TTL_MS = 45_000L

        internal fun isLegacyStarterFakeFriend(card: SolSocialSquareClient.BumpFriendCard): Boolean =
            card.uid.startsWith("seed_", ignoreCase = true) || card.via.equals("seed", ignoreCase = true)

        internal fun isSameSocialUid(a: String, b: String): Boolean {
            val na = a.trim().lowercase()
            val nb = b.trim().lowercase()
            if (na.isEmpty() || nb.isEmpty()) return false
            if (na == nb) return true
            val hexA = na.removePrefix("sol_").removePrefix("ble_")
            val hexB = nb.removePrefix("sol_").removePrefix("ble_")
            return hexA.length >= 6 && hexA == hexB
        }

        /** Truncates [text] cleanly on Unicode codepoint boundaries so its UTF-8 encoding never exceeds [maxBytes]. */
        internal fun truncateUtf8ByCharBoundary(text: String, maxBytes: Int): String {
            if (maxBytes <= 0 || text.isEmpty()) return ""
            val sb = StringBuilder()
            var usedBytes = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                val cpBytes = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (usedBytes + cpBytes > maxBytes) break
                sb.appendCodePoint(cp)
                usedBytes += cpBytes
                i += charCount
            }
            return sb.toString()
        }

        /** Encodes exact `sol_<hex>` suffix + UTF-8 char-boundary truncated display name within 20 BLE bytes. */
        internal fun encodeBleBumpPayload(uid: String, displayName: String): ByteArray {
            val cleanHex = uid.trim()
                .removePrefix("sol_")
                .removePrefix("ble_")
                .filter { it.isLetterOrDigit() }
                .lowercase()
                .take(10)
            val prefix = "$cleanHex|"
            val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
            val remainBytes = (BLE_PAYLOAD_MAX_BYTES - prefixBytes.size).coerceAtLeast(0)
            val safeName = truncateUtf8ByCharBoundary(displayName.trim().replace("|", ""), remainBytes)
            return (prefix + safeName).toByteArray(Charsets.UTF_8)
        }

        /** Decodes BLE service data into exact `(uid = "sol_<hex>", handle = "@sol_<hex6>", displayName)`. */
        internal fun decodeBleBumpPayload(rawBytes: ByteArray): Triple<String, String, String>? {
            if (rawBytes.isEmpty()) return null
            val decoded = runCatching { String(rawBytes, Charsets.UTF_8) }.getOrDefault("")
            val parts = decoded.split('|', limit = 2)
            val rawHex = parts.getOrNull(0)
                ?.trim()
                ?.removePrefix("ble_")
                ?.removePrefix("sol_")
                ?.filter { it.isLetterOrDigit() }
                ?.lowercase()
                .orEmpty()
            if (rawHex.length < 4) return null
            val peerUid = "sol_$rawHex"
            val peerHandle = "@sol_${rawHex.take(6)}"
            val peerName = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "附近的 Sol 伙伴" }
            return Triple(peerUid, peerHandle, peerName)
        }
    }
}
