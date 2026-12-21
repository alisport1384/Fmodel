package com.aaicl.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Read-only provider for short-lived files sent through Android's Sharesheet. */
public final class ShareFileProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) {
        String name=uri.getLastPathSegment();
        if(name!=null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) return "text/markdown";
        if(name!=null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sortOrder) {
        String name=uri.getLastPathSegment(); File root=new File(getContext().getCacheDir(),"shared"); File f=new File(root,name==null?"":name);
        MatrixCursor c=new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE});
        c.addRow(new Object[]{name,f.isFile()?f.length():0}); return c;
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read-only");
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("..") || name.contains("/")) throw new FileNotFoundException("Invalid share file");
        File root = new File(getContext().getCacheDir(), "shared");
        File file = new File(root, name);
        try {
            if (!file.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator) || !file.isFile()) {
                throw new FileNotFoundException("Share file not found");
            }
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("Share file path is invalid");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
}
