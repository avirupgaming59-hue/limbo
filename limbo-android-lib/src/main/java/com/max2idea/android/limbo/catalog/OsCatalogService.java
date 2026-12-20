/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import android.content.Context;

import com.max2idea.android.limbo.storage.StorageManager;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.util.Set;

/**
 * Non-UI backend facade coordinating Phase 1 catalog loading and Phase 2 official
 * source resolution, resumable downloading, checksum verification, and local media management.
 *
 * <p>No UI screens, layouts, resources, or navigation files are modified.
 */
public class OsCatalogService {

    private final OsCatalogModels.OsCatalogDocument catalog;
    private final OfficialSourceResolver resolver;
    private final LocalMediaManager mediaManager;
    private final ResumableIsoDownloader downloader;

    public OsCatalogService(OsCatalogModels.OsCatalogDocument catalog,
                            OfficialSourceResolver resolver,
                            LocalMediaManager mediaManager,
                            ResumableIsoDownloader downloader) {
        this.catalog = catalog;
        this.resolver = resolver;
        this.mediaManager = mediaManager;
        this.downloader = downloader;
    }

    /**
     * Convenience factory wired to production HTTPS fetch/stream transports and app-private media dir.
     */
    public static OsCatalogService createDefault(Context context) throws IOException, JSONException {
        OsCatalogModels.OsCatalogDocument catalog = OsCatalogLoader.loadBundled(context);
        File mediaRoot = new File(context.getFilesDir(), "os_media");
        LocalMediaStore store = new LocalMediaStore(mediaRoot);
        store.load();
        LocalMediaManager manager = new LocalMediaManager(store, new LocalMediaManager.AndroidSafAccessFacade(context));
        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(
                catalog, new OfficialSourceResolver.StrictHttpsMetadataFetcher());
        ResumableIsoDownloader downloader = new ResumableIsoDownloader(
                store, new ResumableIsoDownloader.StrictHttpsStreamTransport());
        return new OsCatalogService(catalog, resolver, manager, downloader);
    }

    public OsCatalogModels.OsCatalogDocument getCatalog() {
        return catalog;
    }

    public OfficialSourceResolver getResolver() {
        return resolver;
    }

    public LocalMediaManager getMediaManager() {
        return mediaManager;
    }

    public ResumableIsoDownloader getDownloader() {
        return downloader;
    }

    /**
     * Resolves an OS version + architecture against official upstream metadata and downloads
     * it directly to local storage (or reuses an existing verified copy).
     */
    public ResumableIsoDownloader.DownloadOutcome resolveAndDownload(
            String osId,
            String version,
            OsCatalogModels.CpuArch guestArch,
            String filesystemType,
            long freeBytes,
            ResumableIsoDownloader.CancellationToken cancellationToken,
            ResumableIsoDownloader.ProgressListener progressListener) {
        OfficialSourceResolver.ResolutionResult res = resolver.resolve(osId, version, guestArch);
        if (!res.isDownloadable()) {
            return new ResumableIsoDownloader.DownloadOutcome(
                    res.status == OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE
                            ? ResumableIsoDownloader.DownloadOutcome.Status.REJECTED_UNSAFE_SOURCE
                            : ResumableIsoDownloader.DownloadOutcome.Status.NETWORK_ERROR,
                    MediaIntegrityVerifier.VerificationState.PENDING,
                    null, null, res.reason, false);
        }
        Set<String> allowed = resolver.buildAllowedDomains(res.entry);
        OfficialSourceAdapter.DownloadSpec spec =
                OfficialSourceAdapter.DownloadSpec.fromResolution(res, guestArch, allowed);
        long effectiveFree = freeBytes >= 0 ? freeBytes : StorageManager.getFreeBytes(mediaManager.getStore().getMediaRootDir());
        return downloader.download(spec, filesystemType, effectiveFree, cancellationToken, progressListener);
    }
}
