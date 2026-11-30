/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * Binder handoff endpoint for Sol Next's Android 16 Background Shell Helper (`${applicationId}.helper`).
 *
 * Strictly verifies caller UID is `Process.SHELL_UID` (2000) or `0` (root), then delegates
 * one-time nonce + identity validation to [SolBgHelperHub.offer].
 */
class SolHelperProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != SolBgHandoff.METHOD_ATTACH) return null
        val ctx = context ?: return null
        val callerUid = Binder.getCallingUid()
        if (callerUid != Process.SHELL_UID && callerUid != SolBgHandoff.ROOT_UID) {
            return Bundle().apply {
                putBoolean(SolBgHandoff.KEY_ACCEPTED, false)
                putString(SolBgHandoff.KEY_REASON, "UnauthorizedCallerUid")
            }
        }
        return SolBgHelperHub.get(ctx).offer(extras, callerUid, Binder.getCallingPid())
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
