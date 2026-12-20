/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Loads the bundled universal OS catalog metadata JSON from assets or any stream.
 * Metadata never hosts OS ISO binaries.
 */
public final class OsCatalogLoader {

    public static final String BUNDLED_CATALOG_ASSET_PATH = "catalog/universal_os_catalog.json";

    private OsCatalogLoader() {
    }

    public static OsCatalogModels.OsCatalogDocument loadBundled(Context context)
            throws IOException, JSONException {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        return loadFromAssets(context.getAssets(), BUNDLED_CATALOG_ASSET_PATH);
    }

    public static OsCatalogModels.OsCatalogDocument loadFromAssets(AssetManager assets, String assetPath)
            throws IOException, JSONException {
        if (assets == null) {
            throw new IllegalArgumentException("AssetManager must not be null");
        }
        try (InputStream in = assets.open(assetPath)) {
            return loadFromStream(in);
        }
    }

    public static OsCatalogModels.OsCatalogDocument loadFromStream(InputStream in)
            throws IOException, JSONException {
        if (in == null) {
            throw new IllegalArgumentException("InputStream must not be null");
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            bos.write(buffer, 0, read);
        }
        return OsCatalogModels.OsCatalogDocument.parse(bos.toString(StandardCharsets.UTF_8.name()));
    }
}
