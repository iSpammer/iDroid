// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.SharedPreferences;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.json.JSONException;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/** Settings' app catalog: apps from AltStore-format sources, installed as any IPA is (Installer). */
final class AppStorePage {
    private static final String SOURCES = "app-sources";
    /** What was fetched while the app has run, so coming back to the page does not fetch it again. */
    private static final Map<String, AppCatalog> loaded = new ConcurrentHashMap<>();

    private final Activity a;
    private final Ui ui;
    private final LinearLayout body;
    private final Device device;
    private final Runnable render;

    private AppStorePage(Activity a, Ui ui, LinearLayout body, Runnable render) {
        this.a = a;
        this.ui = ui;
        this.body = body;
        this.render = render;
        device = Device.current(a);
    }

    static void show(Activity a, Ui ui, LinearLayout body, Runnable render) {
        new AppStorePage(a, ui, body, render).show();
    }

    private SharedPreferences prefs() {
        return a.getSharedPreferences("panel", Activity.MODE_PRIVATE);
    }

    private Set<String> added() {
        return new TreeSet<>(prefs().getStringSet(SOURCES, new TreeSet<>()));
    }

    private void show() {
        ui.paragraph(body, a.getString(R.string.store_note));
        Set<String> urls = new LinkedHashSet<>(java.util.Arrays.asList(AppCatalog.BUILT_IN));
        Set<String> added = added();
        urls.addAll(added);
        for (String url : urls) {
            LinearLayout section = new LinearLayout(a);
            section.setOrientation(LinearLayout.VERTICAL);
            body.addView(section, -1, -2);
            AppCatalog known = loaded.get(url);
            if (known != null) fill(section, url, known);
            else load(section, url);
        }
        LinearLayout sources = ui.card(body, a.getString(R.string.store_sources));
        ui.row(sources, a.getString(R.string.store_add), a.getString(R.string.store_add_detail), v -> add());
        for (String url : added) ui.row(sources, url, a.getString(R.string.store_remove_detail), v -> remove(url));
    }

    private void load(LinearLayout section, String url) {
        section.removeAllViews();
        LinearLayout card = ui.card(section, null);
        ui.row(card, url, a.getString(R.string.store_loading), null);
        String agent = "iDroid/" + UpdateCheck.currentVersion(a);
        new Thread(() -> {
            AppCatalog found = null;
            String error = null;
            try {
                found = AppCatalog.fetch(url, SileoDownload.https(agent));
                loaded.put(url, found);
            } catch (IOException | JSONException | RuntimeException e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            AppCatalog catalog = found;
            String failure = error;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (catalog != null) {
                    fill(section, url, catalog);
                    return;
                }
                section.removeAllViews();
                ui.row(ui.card(section, null), url, a.getString(R.string.store_failed, failure),
                        v -> load(section, url));
            });
        }, "app-source").start();
    }

    private void fill(LinearLayout section, String url, AppCatalog catalog) {
        section.removeAllViews();
        LinearLayout card = ui.card(section, catalog.name.isEmpty() ? url : catalog.name);
        if (catalog.apps.isEmpty()) ui.row(card, a.getString(R.string.store_empty), null, null);
        for (AppCatalog.App app : catalog.apps) ui.row(card, app.name, detail(app), v -> offer(app));
    }

    private static String detail(AppCatalog.App app) {
        StringBuilder s = new StringBuilder(app.developer);
        for (String part : new String[] {app.version, app.size > 0 ? Setup.bytes(app.size) : ""}) {
            if (part.isEmpty()) continue;
            if (s.length() > 0) s.append(" · ");
            s.append(part);
        }
        return s.toString();
    }

    private void offer(AppCatalog.App app) {
        // The address says who serves the app: a source can name any.
        String message = detail(app) + "\n" + java.net.URI.create(app.url).getHost()
                + (app.description.isEmpty() ? "" : "\n\n" + app.description);
        Dialogs.builder(a).setTitle(app.name).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.store_install, (d, which) -> {
                    Installer.download(a, device, app);
                    InstallHistory.show(a);
                }).show();
    }

    private void add() {
        EditText input = new EditText(a);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine();
        input.setTextColor(ui.textPrimary);
        input.setHintTextColor(ui.textSecondary);
        input.setHint("https://");
        Dialogs.builder(a).setTitle(R.string.store_add).setMessage(R.string.store_add_warning).setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, which) -> {
                    String url = AppCatalog.address(input.getText().toString());
                    if (url == null) {
                        android.widget.Toast.makeText(a, R.string.store_bad_address,
                                android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    Set<String> now = added();
                    now.add(url);
                    prefs().edit().putStringSet(SOURCES, now).apply();
                    render.run();
                }).show();
    }

    private void remove(String url) {
        Dialogs.danger(Dialogs.builder(a).setTitle(R.string.store_remove).setMessage(url)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.store_remove_confirm, (d, which) -> {
                    Set<String> now = added();
                    now.remove(url);
                    prefs().edit().putStringSet(SOURCES, now).apply();
                    render.run();
                }).show());
    }
}
