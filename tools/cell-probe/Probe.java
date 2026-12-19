package org.petalos.cellprobe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore.Images.Media;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** Self-instrumentation: exercises storage with the actual probe app's UID. */
public final class Probe extends Instrumentation {
    private Bundle args;
    private static final Uri IMAGES = Media.getContentUri("external_primary");
    private static final String DIR = "Pictures/PetalCellProbe/";

    @Override public void onCreate(Bundle arguments) {
        args = arguments;
        start();
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }

    private static int pixel(InputStream stream) throws Exception {
        try (InputStream in = stream) {
            Bitmap image = BitmapFactory.decodeStream(in);
            require(image != null, "invalid PNG");
            return image.getPixel(0, 0);
        }
    }

    private void check() throws Exception {
        String id = args.getString("id");
        require(id.matches("[a-f0-9]{32}"), "bad run id");
        String name = id + ".png";
        String op = args.getString("op");
        ContentResolver cr = getTargetContext().getContentResolver();
        require(getTargetContext().checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES)
                == PackageManager.PERMISSION_GRANTED, "missing full image permission");
        int expected = Integer.parseInt(args.getString("color"));
        if (op.equals("write")) {
            ContentValues values = new ContentValues();
            values.put(Media.DISPLAY_NAME, name);
            values.put(Media.RELATIVE_PATH, DIR);
            values.put(Media.MIME_TYPE, "image/png");
            values.put(Media.IS_PENDING, 1);
            Uri uri = cr.insert(IMAGES, values);
            require(uri != null, "insert failed");
            try {
                Bitmap png = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
                png.eraseColor(expected);
                try (OutputStream out = cr.openOutputStream(uri)) {
                    require(png.compress(Bitmap.CompressFormat.PNG, 100, out), "write failed");
                }
                values.clear();
                values.put(Media.IS_PENDING, 0);
                require(cr.update(uri, values, null, null) == 1, "publish failed");
            } catch (Exception error) {
                cr.delete(uri, null, null);
                throw error;
            }
        }
        File path = new File(Environment.getExternalStorageDirectory(), DIR + name);
        File alias = new File("/sdcard", DIR + name);
        require(path.getPath().equals("/storage/emulated/0/" + DIR + name),
                "requires primary emulated storage on user 0");
        try (Cursor c = cr.query(IMAGES, new String[]{Media._ID, Media.OWNER_PACKAGE_NAME},
                Media.RELATIVE_PATH + "=? AND " + Media.DISPLAY_NAME + "=?",
                new String[]{DIR, name}, null)) {
            require(c != null, "query failed");
            if (op.equals("absent") || op.equals("hold")) {
                require(c.getCount() == 0, "shared MediaStore row");
                for (File candidate : new File[]{path, alias,
                        new File("/mnt/user/0/emulated/0", DIR + name)}) {
                    require(!candidate.exists(), "foreign path visible: " + candidate);
                    try (InputStream ignored = new FileInputStream(candidate)) {
                        throw new IllegalStateException("foreign path opened: " + candidate);
                    } catch (java.io.FileNotFoundException | SecurityException denied) { }
                }
                if (op.equals("hold")) {
                    Bundle ready = new Bundle();
                    ready.putInt("mountedPid", android.os.Process.myPid());
                    sendStatus(1, ready);
                    Thread.sleep(20000);
                    throw new IllegalStateException("probe-off did not stop this process");
                }
                return;
            }
            if (op.equals("cleanup")) {
                while (c.moveToNext()) {
                    if (getTargetContext().getPackageName().equals(c.getString(1))) {
                        require(cr.delete(ContentUris.withAppendedId(IMAGES, c.getLong(0)),
                                null, null) == 1, "cleanup failed");
                    }
                }
                return;
            }
            require(c.getCount() == 1 && c.moveToFirst(), "expected one matching row");
            Uri uri = ContentUris.withAppendedId(IMAGES, c.getLong(0));
            require(pixel(cr.openInputStream(uri)) == expected, "wrong MediaStore image");
            require(pixel(new FileInputStream(path)) == expected, "wrong filesystem image");
            require(pixel(new FileInputStream(alias)) == expected, "wrong /sdcard image");
        }
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            check();
            result.putString("probe", "PASS");
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            result.putString("probe", error.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
