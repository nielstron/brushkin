package io.github.nielstron.brushkin;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Another app's files (the test APK's assets), readable only with the grant that comes with a
 * share, like Immich's. Java, because the test APK's process has no Kotlin runtime.
 */
public class ShareProvider extends ContentProvider {
    @Override public boolean onCreate() {
        return true;
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        try {
            return getContext().getAssets().openFd(uri.getLastPathSegment());
        } catch (IOException e) {
            throw new FileNotFoundException(uri + ": " + e);
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME});
        c.addRow(new Object[]{uri.getLastPathSegment()});
        return c;
    }

    @Override public String getType(Uri uri) {
        return "image/png";
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
