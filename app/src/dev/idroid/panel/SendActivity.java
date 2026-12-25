// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Locale;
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
    static final String PHOTOS = "dev.idroid.panel.AddToPhotos";
    private Dialogs.Modal converting;
    private ArrayList<Uri> waiting;  // for the answer about the place photos were taken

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

    /** Whether all of them are photos and videos. */
    static boolean media(Context c, ArrayList<Uri> files) {
        for (Uri u : files) {
            String type = type(c, u);
            if (!type.startsWith("image/") && !type.startsWith("video/")) return false;
        }
        return !files.isEmpty();
    }

    private static String type(Context c, Uri u) {
        try {
            String type = c.getContentResolver().getType(u);
            return type == null ? "" : type;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** Asks for the place the photos were taken where Android has blanked it in what it hands over. */
    private void photos(ArrayList<Uri> files) {
        SharedPreferences asked = getSharedPreferences("photos", MODE_PRIVATE);
        if (Build.VERSION.SDK_INT < 29 || asked.getBoolean("place", false)
                || checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            assistant(files);
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean blanked = false;
            for (int i = 0; i < files.size() && !blanked; i++) blanked = placeBlanked(files.get(i));
            boolean ask = blanked;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!ask) {
                    assistant(files);
                    return;
                }
                Dialogs.builder(this).setTitle(R.string.photos_target).setMessage(R.string.photos_place)
                        .setPositiveButton(R.string.photos_place_keep, (d, i) -> {
                            asked.edit().putBoolean("place", true).apply();
                            waiting = files;
                            requestPermissions(new String[] {Manifest.permission.ACCESS_MEDIA_LOCATION}, 1);
                        })
                        .setNegativeButton(R.string.photos_place_without, (d, i) -> {
                            asked.edit().putBoolean("place", true).apply();
                            assistant(files);
                        })
                        .setOnCancelListener(d -> finish())
                        .show();
            });
        }, "photos-place").start();
    }

    /** The media library hands the coordinates over as zeros to who may not see them. */
    private boolean placeBlanked(Uri u) {
        if (!MediaStore.AUTHORITY.equals(u.getAuthority()) || !type(this, u).startsWith("image/")) return false;
        try (ParcelFileDescriptor file = getContentResolver().openFileDescriptor(u, "r")) {
            String latitude = file == null ? null
                    : new ExifInterface(file.getFileDescriptor()).getAttribute(ExifInterface.TAG_GPS_LATITUDE);
            return latitude != null && latitude.matches("0/\\d+(,0/\\d+)*");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (waiting != null) assistant(waiting);
        waiting = null;
    }

    private void assistant(ArrayList<Uri> files) {
        Device device = Device.current(this);
        if (!device.ios()) {
            Toast.makeText(this, R.string.photos_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (Installer.helperAddsPhotos(device.home(this))) {
            add(files, device, false);
            return;
        }
        Dialogs.builder(this).setTitle(R.string.share_install).setMessage(R.string.photos_need_helper)
                .setPositiveButton(R.string.helper_install, (d, i) -> add(files, device, true))
                .setNegativeButton(android.R.string.cancel, (d, i) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void add(ArrayList<Uri> files, Device device, boolean install) {
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean staged = stage(files, device, () -> main.post(() -> {
                if (converting == null && !isDestroyed()) converting = Dialogs.builder(this)
                        .setTitle(R.string.photos_target).setMessage(R.string.photos_converting).setCancelable(false).show();
            }));
            if (staged && install) Installer.installHelper(this, device);
            else if (staged) Installer.openPhotos(device.home(this));
            main.post(() -> {
                if (converting != null) converting.dismiss();
                if (!staged) Toast.makeText(this, R.string.photos_failed, Toast.LENGTH_LONG).show();
                // Starts iOS if it is not running; Assistant opens once the Home Screen is up.
                else startActivity(new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                finish();
            });
        }, "photos").start();
    }

    /** One directory a share, renamed when whole. */
    private boolean stage(ArrayList<Uri> files, Device device, Runnable converting) {
        File inbox = new File(IosFiles.mobile(this, device), "Media/iDroidPhotos");
        // What a share that was killed left behind.
        File[] left = inbox.listFiles((dir, name) -> name.startsWith("."));
        if (left != null) for (File f : left)
            if (System.currentTimeMillis() - f.lastModified() > 86_400_000L) InstallJobs.deletePart(f);
        String id = UUID.randomUUID().toString();
        File part = new File(inbox, "." + id);
        if (!part.mkdirs()) return false;
        IosFiles.shared(inbox);
        IosFiles.shared(part);
        try {
            for (Uri u : files) {
                File f = copy(u, part);
                if (f == null) throw new IOException("Cannot read what was shared");
                prepare(f, u, converting);
            }
            if (!part.renameTo(new File(inbox, id))) throw new IOException("Cannot rename " + part);
            // Asks the daemon to open Assistant, now or when iOS is up (openPhotos in idroid-installd.m).
            new File(inbox, ".open").createNewFile();
            return true;
        } catch (IOException e) {
            Log.w("iDroidPhotos", "Cannot stage what was shared", e);
            InstallJobs.deletePart(part);
            return false;
        }
    }

    /** What iOS needs otherwise than Android has it. The original is kept where that fails. */
    private void prepare(File file, Uri u, Runnable converting) throws IOException {
        String type = type(this, u);
        boolean video = type.startsWith("video/");
        long taken = taken(u, file, video);
        // iOS goes by the extension, and some apps share a name without one.
        String known = MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
        if (known != null && MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension(file)) == null)
            file = renamed(file, file.getName() + "." + known);
        if (video && IosVideo.foreign(file)) {
            converting.run();
            File mp4 = new File(file.getParentFile(), "." + UUID.randomUUID());
            try {
                IosVideo.convert(file, mp4);
                String name = file.getName();
                file.delete();
                file = renamed(mp4, name.substring(0, name.length() - extension(file).length() - 1) + ".mp4");
            } catch (IOException e) {
                Log.w("iDroidPhotos", "Cannot convert a video", e);
                mp4.delete();
            }
        } else if (!video) {
            File clip = new File(file.getParentFile(), file.getName() + ".live");  // paired in Assistant
            try {
                if (MotionPhoto.split(file, clip)) IosFiles.shared(clip);
            } catch (IOException e) {
                Log.w("iDroidPhotos", "Cannot take a motion photo apart", e);
                clip.delete();
            }
        }
        IosFiles.shared(file);
        file.setLastModified(taken);  // its date in Photos; 0 leaves it to what the file itself says
    }

    private static String extension(File file) {
        return file.getName().substring(file.getName().lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private static File renamed(File file, String name) throws IOException {
        File to = new File(file.getParentFile(), name);
        for (int n = 2; to.exists(); n++) to = new File(file.getParentFile(), n + " " + name);
        if (!file.renameTo(to)) throw new IOException("Cannot rename " + file);
        return to;
    }

    /** When it was taken as Android knows it, 0 if the file itself says. */
    private long taken(Uri u, File file, boolean video) {
        long modified = 0;
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int column = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN);
                if (column >= 0 && c.getLong(column) > 0) return c.getLong(column);
                column = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                if (column >= 0) modified = c.getLong(column);
                column = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                if (modified <= 0 && column >= 0) modified = c.getLong(column) * 1000;
            }
        } catch (RuntimeException ignored) { }  // a provider that answers only the columns it was asked for
        try {
            if (!video) return new ExifInterface(file.getPath()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null
                    ? 0 : Math.max(0, modified);
            MediaMetadataRetriever says = new MediaMetadataRetriever();
            try {
                says.setDataSource(file.getPath());
                String date = says.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE);
                return date != null && !date.startsWith("19") && !IosVideo.foreign(file) ? 0 : Math.max(0, modified);
            } finally {
                says.release();
            }
        } catch (IOException | RuntimeException e) {
            return Math.max(0, modified);
        }
    }

    private InputStream open(Uri u) throws IOException {
        if (Build.VERSION.SDK_INT >= 29 && MediaStore.AUTHORITY.equals(u.getAuthority())
                && checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            try {
                return getContentResolver().openInputStream(MediaStore.setRequireOriginal(u));
            } catch (IOException | RuntimeException ignored) { }  // the photo picker's never give it
        }
        return getContentResolver().openInputStream(u);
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
        try (InputStream in = open(u); OutputStream out = new FileOutputStream(f)) {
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
