// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Run on Android with app_process and the panel classes, or on a JVM with org.json on the class path. */
public final class AppCatalogTest {
    private static void same(Object got, Object wanted) {
        if (!wanted.equals(got)) throw new AssertionError(got + ", not " + wanted);
    }

    public static void main(String[] args) throws Exception {
        AppCatalog c = AppCatalog.parse("{\"name\":\"Source\",\"apps\":["
                + "{\"name\":\"New\",\"developerName\":\"Dev\",\"versions\":["
                + "{\"version\":\"2\",\"downloadURL\":\"https://a.example/2.ipa\",\"size\":5,\"sha256\":\"AB\"},"
                + "{\"version\":\"1\",\"downloadURL\":\"https://a.example/1.ipa\"}]},"
                + "{\"name\":\"Old\",\"version\":\"1.0\",\"downloadURL\":\"https://a.example/o.ipa\",\"developerName\":null},"
                + "{\"name\":\"Supporters\",\"patreon\":{},\"downloadURL\":\"https://a.example/p.ipa\"},"
                + "{\"name\":\"Plain\",\"downloadURL\":\"http://a.example/h.ipa\"},"
                + "{\"name\":\"File\",\"downloadURL\":\"file:///data/x.ipa\"},"
                + "{\"name\":\"None\"},{\"downloadURL\":\"https://a.example/n.ipa\"},7]}");
        same(c.name, "Source");
        same(c.apps.size(), 2);
        AppCatalog.App first = c.apps.get(0), old = c.apps.get(1);
        same(first.version + first.url + first.size + first.sha256, "2https://a.example/2.ipa5ab");
        same(old.version + old.url + old.developer + old.size, "1.0https://a.example/o.ipa0");

        same(AppCatalog.address(" apps.example/x.json "), "https://apps.example/x.json");
        for (String bad : new String[] {"", "http://a.example", "file:///x", "https://", "https://u@a.example", "a b"})
            if (AppCatalog.address(bad) != null) throw new AssertionError(bad);

        try {
            AppCatalog.fetch("https://a.example", url -> new ByteArrayInputStream(new byte[(8 << 20) + 1]));
            throw new AssertionError("an endless source was read");
        } catch (IOException expected) { }

        // Any arguments are saved copies of real sources.
        for (String file : args) {
            AppCatalog real = AppCatalog.parse(new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get(file)), StandardCharsets.UTF_8));
            if (real.apps.isEmpty()) throw new AssertionError(file);
            System.out.println(real.name + ": " + real.apps.size());
        }
        System.out.println("AppCatalogTest passed");
    }
}
