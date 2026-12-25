// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * App sources in AltStore's JSON format, which developers of sideloaded apps publish: a list of
 * apps with the address of each one's IPA. iDroid carries none of the apps, only the sources'
 * addresses, and no source needs an Apple Account.
 */
final class AppCatalog {
    /** Sources offered from the start: each is run by its apps' developers or by SideStore. */
    static final String[] BUILT_IN = {
        "https://apps.altstore.io",
        "https://alt.getutm.app",
        "https://provenance-emu.com/apps.json",
        "https://community-apps.sidestore.io/sidecommunity.json",
    };
    private static final int LIMIT = 8 << 20;

    static final class App {
        final String name, developer, description, version, url, sha256;
        final long size;

        App(String name, String developer, String description, String version, String url,
                String sha256, long size) {
            this.name = name;
            this.developer = developer;
            this.description = description;
            this.version = version;
            this.url = url;
            this.sha256 = sha256;
            this.size = size;
        }
    }

    final String name;
    final List<App> apps = new ArrayList<>();

    private AppCatalog(String name) {
        this.name = name;
    }

    /** The https address a user typed or pasted, or null when it is not one. */
    static String address(String typed) {
        String s = typed.trim();
        if (!s.contains("://")) s = "https://" + s;
        try {
            URI u = new URI(s);
            return "https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null
                    && u.getUserInfo() == null ? u.toString() : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    static AppCatalog fetch(String url, SileoDownload.Fetcher fetcher) throws IOException, JSONException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        try (InputStream in = fetcher.open(url)) {
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) != -1; ) {
                if (all.size() + n > LIMIT) throw new IOException("app source too large");
                all.write(buf, 0, n);
            }
        }
        return parse(new String(all.toByteArray(), StandardCharsets.UTF_8));
    }

    static AppCatalog parse(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        AppCatalog catalog = new AppCatalog(text(root, "name"));
        JSONArray apps = root.getJSONArray("apps");
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            // "patreon" marks a build only its developer's paying supporters may download.
            if (app == null || app.has("patreon")) continue;
            // The newest version comes first. Older sources describe the only one in the app itself.
            JSONArray versions = app.optJSONArray("versions");
            JSONObject latest = versions != null ? versions.optJSONObject(0) : null;
            if (latest == null) latest = app;
            String name = text(app, "name"), url = address(text(latest, "downloadURL"));
            if (name.isEmpty() || url == null) continue;
            String sha256 = text(latest, "sha256").toLowerCase(Locale.ROOT);
            catalog.apps.add(new App(name, text(app, "developerName"), text(app, "localizedDescription"),
                    text(latest, "version"), url, sha256, latest.optLong("size")));
        }
        return catalog;
    }

    private static String text(JSONObject o, String key) {
        return o.isNull(key) ? "" : o.optString(key).trim();
    }
}
