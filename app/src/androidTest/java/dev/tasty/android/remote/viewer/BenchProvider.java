package dev.tasty.android.remote.viewer;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Content a WebView can read, for the comparison of local schemes: {@link #PNG_NAME} is a small
 * PNG, anything else is not there.
 *
 * <p>It is Java because the system starts it in the test package's own process, which has none of
 * the Kotlin runtime the tests share with the app under test.
 */
public final class BenchProvider extends ContentProvider {
    /** The address of the provider's content. */
    public static final String CONTENT = "content://dev.tasty.android.bench.test";

    public static final String PNG_NAME = "bench.png";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return PNG_NAME.equals(uri.getLastPathSegment()) ? "image/png" : null;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!PNG_NAME.equals(uri.getLastPathSegment())) throw new FileNotFoundException(uri.toString());
        File file = new File(getContext().getCacheDir(), PNG_NAME);
        if (!file.isFile()) {
            Bitmap bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.RED);
            try (FileOutputStream out = new FileOutputStream(file)) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            } catch (IOException e) {
                throw new FileNotFoundException(e.toString());
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(
            Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
