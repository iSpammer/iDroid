// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.UUID;

/**
 * "Send to iOS" in Android's share sheet, for files: they go to the "From Android" folder of
 * On My iPhone in iOS's Files app (IosFiles). Nothing of its own shows; a toast says what
 * happened. iOS need not be running: the Files app shows the files when it looks.
 *
 * "Add to iOS Photos" (the manifest's alias PHOTOS) takes photos and videos instead: iDroid
 * Assistant, which this opens in iOS, adds them to the Photos library (guest/share/main.m).
 */
public final class SendActivity extends Activity {
    private static final String PHOTOS = "dev.idroid.panel.AddToPhotos";

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Recreated (the manifest keeps it through rotation and resizing; this is for the rest):
        // the first instance's copy is still running, and the share is not taken twice.
        if (savedInstanceState != null) {
            finish();
            return;
        }
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Intent intent = getIntent();
        ArrayList<Uri> files = SharedFiles.files(intent);
        if (files.isEmpty()) {
            finish();
            return;
        }
        if (PHOTOS.equals(intent.getComponent() == null ? null : intent.getComponent().getClassName())) {
            photos(files);
            return;
        }
        File storage = IosFiles.localStorage(this);
        if (storage == null) {
            Toast.makeText(this, R.string.send_no_files_app, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        // Read while this activity lives: the permission to read the files is its.
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            File dir = new File(storage, getString(R.string.send_folder));
            dir.mkdirs();
            IosFiles.shared(dir);
            int done = 0;
            for (Uri u : files) if (copy(u, dir) != null) done++;
            int n = done;
            main.post(() -> {
                Toast.makeText(this, getResources().getQuantityString(R.plurals.send_files_done, n, n, files.size()),
                        Toast.LENGTH_LONG).show();
                finish();
            });
        }, "send").start();
    }

    private void photos(ArrayList<Uri> files) {
        Device device = Device.current(this);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            int message = device.ios() && Installer.helperAddsPhotos(device.home(this)) ? stage(files, device)
                    : R.string.photos_need_helper;
            main.post(() -> {
                if (message != 0) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                else startActivity(new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                finish();
            });
        }, "photos").start();
    }

    /** One directory a share, renamed when whole. Returns what to say, 0 once Assistant was asked to open. */
    private int stage(ArrayList<Uri> files, Device device) {
        File inbox = new File(IosFiles.mobile(this, device), "Media/iDroidPhotos");
        // What a share that was killed left behind.
        File[] left = inbox.listFiles((dir, name) -> name.startsWith("."));
        if (left != null) for (File f : left)
            if (System.currentTimeMillis() - f.lastModified() > 86_400_000L) InstallJobs.deletePart(f);
        String id = UUID.randomUUID().toString();
        File part = new File(inbox, "." + id);
        if (!part.mkdirs()) return R.string.photos_failed;
        IosFiles.shared(inbox);
        IosFiles.shared(part);
        for (Uri u : files) {
            File f = copy(u, part);
            if (f == null) {
                InstallJobs.deletePart(part);
                return R.string.photos_failed;
            }
            // Its date in Photos. 0 leaves it to what the file itself says.
            f.setLastModified(taken(u));
        }
        if (!part.renameTo(new File(inbox, id))) {
            InstallJobs.deletePart(part);
            return R.string.photos_failed;
        }
        return Installer.openPhotos(device.home(this)) ? 0 : R.string.photos_later;
    }

    /** When it was taken as Android's media library knows it, 0 if it does not say. */
    private long taken(Uri u) {
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            int column = c == null || !c.moveToFirst() ? -1 : c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN);
            return column < 0 ? 0 : Math.max(0, c.getLong(column));
        } catch (RuntimeException e) {  // a provider that answers only the columns it was asked for
            return 0;
        }
    }

    /** The copy, null if it failed. */
    private File copy(Uri u, File dir) {
        String name = Installer.displayName(this, u);
        if (name == null || name.isEmpty()) name = u.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "file";
        name = name.replace('/', '_');
        if (name.startsWith(".")) name = "_" + name;
        File f = new File(dir, name);
        for (int k = 2; f.exists(); k++) {
            int dot = name.lastIndexOf('.');
            f = new File(dir, (dot > 0 ? name.substring(0, dot) : name) + " (" + k + ")" + (dot > 0 ? name.substring(dot) : ""));
        }
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(f)) {
            if (in == null) throw new IOException("no stream");
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        } catch (IOException | SecurityException e) {
            f.delete();
            return null;
        }
        IosFiles.shared(f);
        return f;
    }
}
