/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Global & Domestic Author Contact Dialog)
 */

package ai.sol.next.canvas.v8

import ai.sol.next.R
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.i18n.LocalSolStrings
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Global & Domestic Author Contact Dialog:
 * - International channels (1-tap Email, GitHub Profile, GitHub Discussions, Official Website)
 * - China domestic channels (WeChat QR with 1-tap Save to Gallery + RedNote ID)
 */
@Composable
fun SolAuthorContactDialog(
    onDismiss: () -> Unit,
    isDark: Boolean = isSystemInDarkTheme(),
) {
    val context = LocalContext.current
    val i18n = LocalSolStrings.current
    val palette = rememberOrbitPalette(isDark)
    val scope = rememberCoroutineScope()
    var savingQr by remember { mutableStateOf(false) }
    var welfareSelectorOpen by remember { mutableStateOf(false) }

    val title = ai.sol.next.i18n.solTr("联系方式 · 全球与国内通道", "Contact · Global & Direct")
    val subtitle = ai.sol.next.i18n.solTr("codex go · 欢迎全球用户反馈建议、Bug 或商务合作", "codex go · Global feedback, bug reports & collaborations welcome")
    val saveQrLabel = ai.sol.next.i18n.solTr("保存微信二维码", "Save WeChat QR")
    val savedToast = ai.sol.next.i18n.solTr("已保存微信二维码到相册", "WeChat QR saved to Gallery")
    val saveFailedToast = ai.sol.next.i18n.solTr("保存微信二维码失败，请检查存储/相册权限后重试", "Failed to save WeChat QR to Gallery")
    val copyFailedToast = ai.sol.next.i18n.solTr("复制失败，系统剪贴板不可用", "Copy failed: clipboard unavailable")

    fun copyAndToast(label: String, text: String, msg: String) {
        val copied = runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runCatching false
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
        runCatching { Toast.makeText(context, if (copied) msg else copyFailedToast, Toast.LENGTH_SHORT).show() }
    }

    fun openExternal(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x8A000000))
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 640.dp)
                    .shadow(if (palette.isDark) 12.dp else 22.dp, RoundedCornerShape(26.dp), clip = false)
                    .clip(RoundedCornerShape(26.dp))
                    .background(palette.sheetBg)
                    .border(1.dp, palette.border, RoundedCornerShape(26.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = title,
                        style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = subtitle,
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .testTag("sol-author-qr-dialog"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Highlighted Public-Welfare Quota Grant Channel (Children <16 in underprivileged areas, Teachers, Students)
                    ContactPillRow(
                        palette = palette,
                        label = ai.sol.next.i18n.solTr("公益额度申请（贫困地区16岁以下儿童 · 教师 · 学生）", "Public-Welfare Quota (Underprivileged Children <16 · Teachers · Students)"),
                        actionLabel = ai.sol.next.i18n.solTr("选择身份申请", "Apply"),
                        onTapBody = { welfareSelectorOpen = true },
                        onTapAction = { welfareSelectorOpen = true },
                    )
                    // International Contact Section (Email + GitHub + X Group + Global Discussions + Website)
                    val copiedEmailPrefix = ai.sol.next.i18n.solTr("已复制邮箱：", "Copied email: ")
                    val emailCopiedSep = if (copiedEmailPrefix.endsWith(" ") || copiedEmailPrefix.endsWith("：")) "" else " "
                    val emailLabelPrefix = ai.sol.next.i18n.solTr("国际邮箱：", "Email: ")
                    val emailLabelSep = if (emailLabelPrefix.endsWith(" ") || emailLabelPrefix.endsWith("：")) "" else " "
                    val copiedXGroupMsg = ai.sol.next.i18n.solTr("已复制 X 用户交流群链接", "Copied X User Group link")
                    val copiedXProfileMsg = ai.sol.next.i18n.solTr("已复制 X 主页链接", "Copied X profile URL")
                    val copiedGhRepoMsg = ai.sol.next.i18n.solTr("已复制开源仓库链接", "Copied GitHub repo URL")
                    ContactPillRow(
                        palette = palette,
                        label = "$emailLabelPrefix$emailLabelSep$AUTHOR_EMAIL",
                        actionLabel = ai.sol.next.i18n.solTr("发邮件", "Mail"),
                        onTapBody = {
                            copyAndToast("sol_email", AUTHOR_EMAIL, "$copiedEmailPrefix$emailCopiedSep$AUTHOR_EMAIL")
                        },
                        onTapAction = { openExternal("mailto:$AUTHOR_EMAIL?subject=codex%20go%20Feedback") },
                    )
                    ContactPillRow(
                        palette = palette,
                        label = ai.sol.next.i18n.solTr("X 官方用户交流群 · codex go", "Official X User Group · codex go"),
                        actionLabel = ai.sol.next.i18n.solTr("加入", "Join"),
                        onTapBody = {
                            copyAndToast("sol_x_group", AUTHOR_X_GROUP_URL, copiedXGroupMsg)
                        },
                        onTapAction = { openExternal(AUTHOR_X_GROUP_URL) },
                    )
                    ContactPillRow(
                        palette = palette,
                        label = "X (Twitter): @sqr5u4",
                        actionLabel = ai.sol.next.i18n.solTr("关注", "Follow"),
                        onTapBody = {
                            copyAndToast("sol_x", AUTHOR_X_PROFILE_URL, copiedXProfileMsg)
                        },
                        onTapAction = { openExternal(AUTHOR_X_PROFILE_URL) },
                    )
                    ContactPillRow(
                        palette = palette,
                        label = ai.sol.next.i18n.solTr("GitHub 开源仓库 · 点个 Star 支持", "GitHub Repo · Star codex go"),
                        actionLabel = ai.sol.next.i18n.solTr("点 Star", "Star"),
                        onTapBody = {
                            copyAndToast("sol_gh_repo", AUTHOR_GITHUB_REPO_URL, copiedGhRepoMsg)
                        },
                        onTapAction = { openExternal(AUTHOR_GITHUB_REPO_URL) },
                    )
                    ContactPillRow(
                        palette = palette,
                        label = ai.sol.next.i18n.solTr("全球社区讨论 (GitHub Discussions)", "Global Community · GitHub Discussions"),
                        actionLabel = ai.sol.next.i18n.solTr("进入", "Join"),
                        onTapBody = { openExternal(AUTHOR_DISCUSSIONS_URL) },
                        onTapAction = { openExternal(AUTHOR_DISCUSSIONS_URL) },
                    )
                    ContactPillRow(
                        palette = palette,
                        label = ai.sol.next.i18n.solTr("codex go 官网", "codex go website"),
                        actionLabel = ai.sol.next.i18n.solTr("访问", "Visit"),
                        onTapBody = { openExternal(AUTHOR_WEBSITE_URL) },
                        onTapAction = { openExternal(AUTHOR_WEBSITE_URL) },
                    )

                    // China Domestic Channels (RedNote + WeChat QR)
                    ContactPillRow(
                        palette = palette,
                        label = ai.sol.next.i18n.solTr("小红书 (RedNote)：871348474", "RedNote (Xiaohongshu): 871348474"),
                        actionLabel = ai.sol.next.i18n.solTr("复制", "Copy"),
                        onTapBody = { copyAndToast("sol_xhs", "871348474", i18n.copiedToast) },
                        onTapAction = { copyAndToast("sol_xhs", "871348474", i18n.copiedToast) },
                    )

                    Box(
                        Modifier
                            .widthIn(max = 210.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .border(1.dp, palette.border, RoundedCornerShape(16.dp))
                            .padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.sol_author_wechat_qr),
                            contentDescription = ai.sol.next.i18n.solTr("微信二维码", "WeChat QR"),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(0.72f)
                                .clip(RoundedCornerShape(10.dp)),
                        )
                    }
                    Text(
                        text = ai.sol.next.i18n.solTr(
                            "微信扫一扫也可直接联系，海外用户推荐使用国际邮箱或 GitHub Discussions",
                            "International users: reach out anytime via Email or GitHub Discussions. WeChat QR above is also available.",
                        ),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                        color = palette.ink2,
                        textAlign = TextAlign.Center,
                    )
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 46.dp)
                            .clip(SolShapes.Pill)
                            .background(palette.surfaceHigh)
                            .border(0.75.dp, palette.border, SolShapes.Pill)
                            .dawnPressable(onClick = onDismiss, pressedScale = 0.95f)
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = i18n.close,
                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            color = palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 46.dp)
                            .clip(SolShapes.Pill)
                            .background(palette.blue)
                            .dawnPressable(
                                enabled = !savingQr,
                                onClick = {
                                    if (savingQr) return@dawnPressable
                                    savingQr = true
                                    val appCtx = context.applicationContext
                                    scope.launch(Dispatchers.IO) {
                                        val ok = saveAuthorQrToGallery(appCtx)
                                        withContext(Dispatchers.Main) {
                                            savingQr = false
                                            runCatching {
                                                Toast.makeText(
                                                    appCtx,
                                                    if (ok) savedToast else saveFailedToast,
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    }
                                },
                                pressedScale = 0.95f,
                                strongHaptic = true,
                            )
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = saveQrLabel,
                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            color = palette.onBlue,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    if (welfareSelectorOpen) {
        ai.sol.next.canvas.orbit.OrbitWelfareGrantSelectorDialog(
            isDark = isDark,
            onDismiss = { welfareSelectorOpen = false },
        )
    }
}

@Composable
private fun ContactPillRow(
    palette: OrbitPalette,
    label: String,
    actionLabel: String,
    onTapBody: () -> Unit,
    onTapAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(SolShapes.Pill)
            .background(palette.blueContainer.copy(alpha = if (palette.isDark) 0.45f else 0.72f))
            .border(0.6.dp, palette.border, SolShapes.Pill)
            .dawnPressable(onClick = onTapBody, pressedScale = 0.98f)
            .padding(start = 13.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = palette.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(SolShapes.Pill)
                .background(palette.blue)
                .dawnPressable(onClick = onTapAction, pressedScale = 0.94f)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = actionLabel,
                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                color = palette.onBlue,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

const val AUTHOR_EMAIL = "chongyangzhang92@gmail.com"
const val AUTHOR_GITHUB_URL = "https://github.com/chongyangzhang92-hub/codex-go"
const val AUTHOR_GITHUB_REPO_URL = "https://github.com/chongyangzhang92-hub/codex-go"
const val AUTHOR_DISCUSSIONS_URL = "https://github.com/chongyangzhang92-hub/codex-go/discussions"
const val AUTHOR_X_GROUP_URL = "https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l"
const val AUTHOR_X_PROFILE_URL = "https://x.com/sqr5u4"
const val AUTHOR_WEBSITE_URL = "https://solnext.app/"

private fun saveAuthorQrToGallery(context: Context): Boolean = runCatching {
    val bmp = BitmapFactory.decodeResource(context.resources, R.drawable.sol_author_wechat_qr) ?: return@runCatching false
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "CodexGo_WeChat_QR.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SolNext")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: run {
        bmp.recycle()
        return@runCatching false
    }
    var published = false
    try {
        val outStream = resolver.openOutputStream(uri) ?: return@runCatching false
        val compressed = outStream.use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 96, out).also { out.flush() }
        }
        if (!compressed) return@runCatching false
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        published = resolver.update(uri, values, null, null) > 0
        published
    } catch (_: Throwable) {
        false
    } finally {
        if (!published) {
            runCatching { resolver.delete(uri, null, null) }
        }
        bmp.recycle()
    }
}.getOrDefault(false)
