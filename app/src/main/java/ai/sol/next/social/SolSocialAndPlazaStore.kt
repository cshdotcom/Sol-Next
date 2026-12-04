/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.social

import ai.sol.next.SolNextApp
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.social.SolSocialSquareClient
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * **Sol Open-Source Plugin Plaza + Mature X-Style Global Square + Phone-to-Phone Tap-to-Befriend Store**.
 *
 * Bridges:
 *  - Persisted local social identity (`uid`, `displayName`, `@handle`, `bio`), mutual friends, blocked UIDs
 *  - Live X-style Global Square feed (merged with curated starter posts so offline & first-run feel alive)
 *  - Live Open-Source Plugin Plaza catalog (VPS + GitHub Raw + offline curated plugins)
 *  - Real Phone-to-Phone "碰一碰交友" via **Android NFC NDEF + Nearby BLE (`0000501A`) + QR / Deep-Link (`solnext://friend?...`)**!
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
        val feedPosts: List<SolSocialSquareClient.SocialPost> = SolSocialSquareClient.starterCommunityPosts(),
        val feedLoading: Boolean = false,
        val activeFeedTab: String = "for_you", // for_you | following | plugins | friends
        val friends: List<SolSocialSquareClient.BumpFriendCard> = emptyList(),
        val followingUids: Set<String> = emptySet(),
        val blockedUids: Set<String> = emptySet(),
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

    private val persistedInit = loadPersisted()
    private val _state = MutableStateFlow(
        UiState(
            profile = persistedInit.profile,
            feedPosts = mergePosts(persistedInit.localPosts, SolSocialSquareClient.starterCommunityPosts(), persistedInit.blockedUids, persistedInit.followingUids),
            friends = persistedInit.friends,
            followingUids = persistedInit.followingUids,
            blockedUids = persistedInit.blockedUids,
            nfcHardwareSupported = runCatching { NfcAdapter.getDefaultAdapter(app) != null }.getOrDefault(false),
            nfcEnabled = runCatching { NfcAdapter.getDefaultAdapter(app)?.isEnabled == true }.getOrDefault(false),
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var bleAdvertiseCallback: AdvertiseCallback? = null
    private var bleScanCallback: ScanCallback? = null

    fun syncIdentityFromAccount() {
        val acc = app.auth.account.value ?: return
        val cur = _state.value.profile
        if (cur.displayName.startsWith("Sol 探索者") && acc.displayName.isNotBlank()) {
            updateProfile(
                displayName = acc.displayName,
                handle = cur.handle,
                bio = cur.bio,
            )
        }
    }

    fun updateProfile(displayName: String, handle: String, bio: String, featuredPluginId: String = "", featuredPluginName: String = "") {
        val cleanName = displayName.trim().ifBlank { _state.value.profile.displayName }.take(24)
        val cleanHandle = SolSocialSquareClient.normalizeHandle(handle.ifBlank { _state.value.profile.handle })
        val cleanBio = bio.trim().take(120)
        val nextProf = _state.value.profile.copy(
            displayName = cleanName,
            handle = cleanHandle,
            bio = cleanBio,
            featuredPluginId = featuredPluginId.ifBlank { _state.value.profile.featuredPluginId },
            featuredPluginName = featuredPluginName.ifBlank { _state.value.profile.featuredPluginName },
        )
        _state.value = _state.value.copy(profile = nextProf)
        savePersisted()
    }

    fun buildMyBumpCard(): SolSocialSquareClient.BumpFriendCard {
        val p = _state.value.profile
        val topPlugin = app.universalPlugins.installedPlazaPlugins().firstOrNull()
        return SolSocialSquareClient.BumpFriendCard(
            uid = p.uid,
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
        _state.value = _state.value.copy(lastBumpBanner = null)
    }

    suspend fun refreshPluginPlaza(query: String = "", category: String = "all") {
        _state.value = _state.value.copy(plazaLoading = true)
        val fetched = SolPluginPlazaSpec.fetchPlazaCatalog()
        _state.value = _state.value.copy(
            plazaPlugins = fetched,
            plazaLoading = false,
        )
    }

    suspend fun submitPluginToPlaza(manifest: SolPluginPlazaSpec.SolPluginManifest): SolPluginPlazaSpec.SubmitResult {
        val res = SolPluginPlazaSpec.submitPluginToPlaza(manifest)
        val savedPlugin = res.plugin
        if (res.ok && savedPlugin != null) {
            val merged = listOf(savedPlugin) + _state.value.plazaPlugins.filterNot { it.id == savedPlugin.id }
            _state.value = _state.value.copy(plazaPlugins = merged)
        }
        return res
    }

    suspend fun refreshFeed(tab: String = _state.value.activeFeedTab, query: String = "") {
        _state.value = _state.value.copy(activeFeedTab = tab, feedLoading = true)
        val st = _state.value
        val remoteRes = SolSocialSquareClient.fetchFeed(
            tab = tab,
            viewerUid = st.profile.uid,
        )
        val remote = remoteRes.data.orEmpty().ifEmpty { SolSocialSquareClient.starterCommunityPosts() }
        val local = loadPersisted().localPosts
        _state.value = _state.value.copy(
            feedPosts = mergePosts(local, remote, st.blockedUids, st.followingUids),
            feedLoading = false,
        )
    }

    suspend fun publishPost(
        content: String,
        parentPostId: String = "",
        attachedPlugin: SolPluginPlazaSpec.SolPluginManifest? = null,
    ): SolSocialSquareClient.ActionResult<SolSocialSquareClient.SocialPost> {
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
            authorUid = prof.uid,
            authorName = prof.displayName,
            authorHandle = prof.handle,
            authorBio = prof.bio,
            content = content,
            parentPostId = parentPostId,
            pluginCard = summary,
        )
        val post = res.data ?: return res
        val updated = listOf(post) + _state.value.feedPosts.map { existing ->
            if (parentPostId.isNotBlank() && existing.id == parentPostId) {
                existing.copy(replyCount = existing.replyCount + 1)
            } else existing
        }
        _state.value = _state.value.copy(feedPosts = updated)
        savePersisted(extraLocalPost = post)
        return res
    }

    suspend fun toggleLike(postId: String) {
        val viewerUid = _state.value.profile.uid
        _state.value = _state.value.copy(
            feedPosts = _state.value.feedPosts.map { p ->
                if (p.id == postId) {
                    val next = !p.likedByMe
                    p.copy(likedByMe = next, likeCount = (p.likeCount + if (next) 1 else -1).coerceAtLeast(0))
                } else p
            },
        )
        SolSocialSquareClient.togglePostAction(postId, "like", viewerUid)
    }

    suspend fun toggleRepost(postId: String) {
        val viewerUid = _state.value.profile.uid
        _state.value = _state.value.copy(
            feedPosts = _state.value.feedPosts.map { p ->
                if (p.id == postId) {
                    val next = !p.repostedByMe
                    p.copy(repostedByMe = next, repostCount = (p.repostCount + if (next) 1 else -1).coerceAtLeast(0))
                } else p
            },
        )
        SolSocialSquareClient.togglePostAction(postId, "repost", viewerUid)
    }

    suspend fun toggleFollow(targetUid: String) {
        val cur = _state.value
        if (targetUid.isBlank() || targetUid == cur.profile.uid) return
        val nextSet = if (targetUid in cur.followingUids) cur.followingUids - targetUid else cur.followingUids + targetUid
        _state.value = cur.copy(
            followingUids = nextSet,
            feedPosts = cur.feedPosts.map { p ->
                if (p.authorUid == targetUid) p.copy(followingAuthor = targetUid in nextSet) else p
            },
        )
        savePersisted()
        SolSocialSquareClient.toggleFollow(cur.profile.uid, targetUid)
    }

    fun blockUser(targetUid: String) {
        if (targetUid.isBlank() || targetUid == _state.value.profile.uid) return
        val nextBlocked = _state.value.blockedUids + targetUid
        _state.value = _state.value.copy(
            blockedUids = nextBlocked,
            feedPosts = _state.value.feedPosts.filterNot { it.authorUid in nextBlocked },
        )
        savePersisted()
    }

    suspend fun reportPost(postId: String, reason: String = "spam"): Boolean =
        SolSocialSquareClient.reportPost(postId, _state.value.profile.uid, reason)

    /** Handles incoming `solnext://friend?...` from NFC tap, Nearby BLE discovery, QR scan, or share link! */
    fun handleIncomingFriendUri(rawUri: String, via: String = "bump"): SolSocialSquareClient.BumpFriendCard? {
        val parsed = SolSocialSquareClient.parseBumpFriendUri(rawUri, via = via) ?: return null
        if (parsed.uid == _state.value.profile.uid) {
            _state.value = _state.value.copy(lastBumpBanner = "这是你自己的名片哦，请碰一碰好友的手机 ✨")
            return parsed
        }
        val nextFriends = listOf(parsed) + _state.value.friends.filterNot { it.uid == parsed.uid }
        val nextFollowing = _state.value.followingUids + parsed.uid
        _state.value = _state.value.copy(
            friends = nextFriends,
            followingUids = nextFollowing,
            lastBumpBanner = "🎉 碰一碰交友成功！已与「${parsed.displayName}」(${parsed.handle}) 互为好友",
        )
        savePersisted()
        app.appScope.launch(Dispatchers.IO) {
            SolSocialSquareClient.syncBumpFriend(buildMyBumpCard(), parsed)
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
        val nextFriends = listOf(card) + _state.value.friends.filterNot { it.uid == card.uid }
        val nextFollowing = _state.value.followingUids + card.uid
        _state.value = _state.value.copy(
            friends = nextFriends,
            followingUids = nextFollowing,
            lastBumpBanner = "🎉 碰一碰交友成功！已与附近「${card.displayName}」互为好友",
        )
        savePersisted()
        app.appScope.launch(Dispatchers.IO) {
            SolSocialSquareClient.syncBumpFriend(buildMyBumpCard(), card)
        }
        return card
    }

    /** Starts Nearby BLE Bump-to-Befriend Advertising & Scanning (strictly guarded by runtime permissions!). */
    @SuppressLint("MissingPermission")
    fun startBumpRadar(): Pair<Boolean, String> {
        val nfcAdapter = runCatching { NfcAdapter.getDefaultAdapter(app) }.getOrNull()
        _state.value = _state.value.copy(
            bumpRadarActive = true,
            nfcHardwareSupported = nfcAdapter != null,
            nfcEnabled = nfcAdapter?.isEnabled == true,
        )
        val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            return true to "NFC / 二维码碰一碰已就绪（开启蓝牙后可自动感应附近 Sol 好友）"
        }
        val canAdvertise = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        val canScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

        var advStarted = false
        var scanStarted = false
        val serviceUuid = ParcelUuid(SOL_BUMP_BLE_UUID)

        if (canAdvertise) {
            runCatching {
                val advertiser = adapter.bluetoothLeAdvertiser ?: return@runCatching
                val p = _state.value.profile
                // Compact payload <= 22 bytes: `uid8|shortName`
                val payload = "${p.uid.take(8)}|${p.displayName.take(8)}".toByteArray(Charsets.UTF_8).take(20).toByteArray()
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
                        _state.value = _state.value.copy(bleAdvertising = true)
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
                        val decoded = runCatching { String(rawBytes, Charsets.UTF_8) }.getOrDefault("")
                        val parts = decoded.split('|', limit = 2)
                        val peerUid = parts.getOrNull(0)?.trim().orEmpty()
                        val peerName = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "附近的 Sol 伙伴" }
                        if (peerUid.isBlank() || _state.value.profile.uid.startsWith(peerUid)) return
                        val peer = NearbyPeer(
                            uid = "ble_$peerUid",
                            displayName = peerName,
                            handle = "@sol_${peerUid.take(6)}",
                            rssi = result.rssi,
                        )
                        val next = listOf(peer) + _state.value.nearbyPeers.filterNot { it.uid == peer.uid }
                        _state.value = _state.value.copy(nearbyPeers = next.take(12))
                    }
                }
                bleScanCallback = cb
                scanner.startScan(listOf(filter), settings, cb)
                scanStarted = true
                _state.value = _state.value.copy(bleScanning = true)
            }
        }

        val status = when {
            advStarted && scanStarted -> "✓ 蓝牙近场雷达 + NFC 碰一碰双通道已启动，贴近另一台手机即可秒加好友"
            else -> "✓ 碰一碰名片已就绪（授予附近设备蓝牙权限可解锁双机贴近自动感应）"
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
        _state.value = _state.value.copy(
            bumpRadarActive = false,
            bleAdvertising = false,
            bleScanning = false,
        )
    }

    private fun mergePosts(
        local: List<SolSocialSquareClient.SocialPost>,
        remote: List<SolSocialSquareClient.SocialPost>,
        blocked: Set<String>,
        following: Set<String>,
    ): List<SolSocialSquareClient.SocialPost> {
        val seen = LinkedHashMap<String, SolSocialSquareClient.SocialPost>()
        (local + remote).forEach { post ->
            if (post.authorUid !in blocked) {
                seen.putIfAbsent(post.id, post.copy(followingAuthor = post.authorUid in following || post.followingAuthor))
            }
        }
        return seen.values.sortedByDescending { it.createdAtMs }
    }

    private fun savePersisted(extraLocalPost: SolSocialSquareClient.SocialPost? = null) {
        synchronized(lock) {
            val prevLocal = loadPersisted().localPosts
            val nextLocal = if (extraLocalPost != null) {
                (listOf(extraLocalPost) + prevLocal.filterNot { it.id == extraLocalPost.id }).take(40)
            } else {
                prevLocal
            }
            val cur = _state.value
            val snap = PersistedSocialState(
                profile = cur.profile,
                friends = cur.friends.take(200),
                followingUids = cur.followingUids,
                blockedUids = cur.blockedUids,
                localPosts = nextLocal,
            )
            runCatching {
                storeFile.parentFile?.mkdirs()
                storeFile.writeText(json.encodeToString(snap))
            }
        }
    }

    private fun loadPersisted(): PersistedSocialState = runCatching {
        if (storeFile.exists()) {
            json.decodeFromString<PersistedSocialState>(storeFile.readText())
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
        )
    }

    companion object {
        val SOL_BUMP_BLE_UUID: UUID = UUID.fromString("0000501A-0000-1000-8000-00805F9B34FB")
    }
}
