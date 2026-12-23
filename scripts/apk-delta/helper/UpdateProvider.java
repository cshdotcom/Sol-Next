// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.updater;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** The installer receives a temporary, read-only grant to exactly one private file. */
public final class UpdateProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://ai.sol.next.updater.files/solnext.apk");
    static final String MIME = "application/vnd.android.package-archive";
    static File verified(Context context) { return new File(context.getCacheDir(), "verified.apk"); }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return URI.equals(uri) ? MIME : null; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!URI.equals(uri) || !"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(verified(getContext()), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String sort) {
        if (!URI.equals(uri)) throw new IllegalArgumentException();
        if (columns == null) columns = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor result = new MatrixCursor(columns, 1);
        MatrixCursor.RowBuilder row = result.newRow();
        for (String name : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(name)) row.add("solnext.apk");
            else if (OpenableColumns.SIZE.equals(name)) row.add(verified(getContext()).length());
            else row.add(null);
        }
        return result;
    }

    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String w, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String w, String[] a) { throw new UnsupportedOperationException(); }
}
