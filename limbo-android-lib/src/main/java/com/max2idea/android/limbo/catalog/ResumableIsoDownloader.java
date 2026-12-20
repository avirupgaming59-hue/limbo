/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import com.max2idea.android.limbo.storage.StorageManager;

import org.json.JSONException;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Streaming, resumable, bounded-memory HTTPS ISO downloader backed by {@link LocalMediaStore}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>HTTPS-only endpoints with manual redirect validation on every hop via {@link OfficialSourcePolicy}.</li>
 *   <li>Bounded 64 KiB streaming buffer (safe for low-memory ARM64 Android devices).</li>
 *   <li>HTTP Range resume ({@code 206 Partial Content}) validated against {@code ETag}/{@code Last-Modified}
 *       and {@code Content-Range}; safe restart from 0 on {@code 200 OK}, {@code 416}, or validator mismatch.</li>
 *   <li>Exponential-backoff retry on transient failures, honoring cancellation.</li>
 *   <li>Duplicate-download prevention across concurrent calls and already-verified local media.</li>
 *   <li>Pre-flight storage &amp; FAT32 (4 GiB - 1) check via {@link StorageManager#checkFileFits}.</li>
 *   <li>Isolated {@code .part} temp file + {@code fd.sync()} + checksum verification + atomic rename only on pass.</li>
 *   <li>Never silently promotes unverified downloads when no official checksum is available.</li>
 *   <li>Optional detached {@link MediaIntegrityVerifier.SignatureVerifier} hook.</li>
 * </ul>
 */
public class ResumableIsoDownloader {

    public static final int STREAM_BUFFER_BYTES = 64 * 1024;
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 15_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 30_000;
    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final long DEFAULT_INITIAL_BACKOFF_MS = 500L;

    public interface CancellationToken {
        boolean isCancelled();
    }

    public static final class SimpleCancellationToken implements CancellationToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        public void cancel() {
            cancelled.set(true);
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public interface ProgressListener {
        void onProgress(DownloadProgress progress);
    }

    public static final class DownloadProgress {
        public final String recordId;
        public final long bytesDownloaded;
        public final long totalBytes;
        public final boolean resumed;
        public final int attempt;
        public final MediaIntegrityVerifier.VerificationState verificationState;

        public DownloadProgress(String recordId,
                                long bytesDownloaded,
                                long totalBytes,
                                boolean resumed,
                                int attempt,
                                MediaIntegrityVerifier.VerificationState verificationState) {
            this.recordId = recordId;
            this.bytesDownloaded = bytesDownloaded;
            this.totalBytes = totalBytes;
            this.resumed = resumed;
            this.attempt = attempt;
            this.verificationState = verificationState;
        }
    }

    public static final class StreamResponse implements Closeable {
        public final int statusCode;
        public final String locationHeader;
        public final String eTag;
        public final String lastModified;
        public final String contentRange;
        public final String acceptRanges;
        public final long contentLength;
        public final InputStream bodyStream;
        private final Closeable closer;

        public StreamResponse(int statusCode,
                              String locationHeader,
                              String eTag,
                              String lastModified,
                              String contentRange,
                              String acceptRanges,
                              long contentLength,
                              InputStream bodyStream,
                              Closeable closer) {
            this.statusCode = statusCode;
            this.locationHeader = locationHeader == null ? "" : locationHeader;
            this.eTag = eTag == null ? "" : eTag;
            this.lastModified = lastModified == null ? "" : lastModified;
            this.contentRange = contentRange == null ? "" : contentRange;
            this.acceptRanges = acceptRanges == null ? "" : acceptRanges;
            this.contentLength = contentLength;
            this.bodyStream = bodyStream;
            this.closer = closer;
        }

        public boolean isRedirect() {
            return statusCode == 301 || statusCode == 302 || statusCode == 303
                    || statusCode == 307 || statusCode == 308;
        }

        public boolean supportsRanges() {
            return acceptRanges.toLowerCase(Locale.US).contains("bytes") || statusCode == 206;
        }

        @Override
        public void close() {
            if (bodyStream != null) {
                try {
                    bodyStream.close();
                } catch (IOException ignore) {
                }
            }
            if (closer != null) {
                try {
                    closer.close();
                } catch (IOException ignore) {
                }
            }
        }
    }

    public interface HttpStreamTransport {
        StreamResponse open(String httpsUrl, Map<String, String> requestHeaders) throws IOException;
    }

    public static final class DownloadOutcome {
        public enum Status {
            VERIFIED_COMPLETE,
            REUSED_EXISTING,
            DOWNLOADED_UNVERIFIED,
            CANCELLED,
            DUPLICATE_IN_PROGRESS,
            REJECTED_UNSAFE_SOURCE,
            INSUFFICIENT_STORAGE,
            CHECKSUM_FAILED,
            SIGNATURE_FAILED,
            NETWORK_ERROR
        }

        public final Status status;
        public final MediaIntegrityVerifier.VerificationState verificationState;
        public final LocalMediaStore.LocalMediaRecord record;
        public final File finalFile;
        public final String message;
        public final boolean resumed;

        public DownloadOutcome(Status status,
                               MediaIntegrityVerifier.VerificationState verificationState,
                               LocalMediaStore.LocalMediaRecord record,
                               File finalFile,
                               String message,
                               boolean resumed) {
            this.status = status;
            this.verificationState = verificationState;
            this.record = record;
            this.finalFile = finalFile;
            this.message = message == null ? "" : message;
            this.resumed = resumed;
        }

        public boolean isReadyForInstall() {
            return (status == Status.VERIFIED_COMPLETE || status == Status.REUSED_EXISTING)
                    && record != null && record.isReadyForInstall();
        }
    }

    private final LocalMediaStore mediaStore;
    private final HttpStreamTransport transport;
    private final MediaIntegrityVerifier.SignatureVerifier signatureVerifier;
    private final int maxRedirectHops;
    private final int maxRetries;
    private final long initialBackoffMs;
    private final Sleeper sleeper;
    private final Set<String> activeDownloads = ConcurrentHashMap.newKeySet();

    public ResumableIsoDownloader(LocalMediaStore mediaStore, HttpStreamTransport transport) {
        this(mediaStore, transport, null,
                OfficialSourcePolicy.DEFAULT_MAX_REDIRECT_HOPS,
                DEFAULT_MAX_RETRIES,
                DEFAULT_INITIAL_BACKOFF_MS,
                Thread::sleep);
    }

    public ResumableIsoDownloader(LocalMediaStore mediaStore,
                                  HttpStreamTransport transport,
                                  MediaIntegrityVerifier.SignatureVerifier signatureVerifier,
                                  int maxRedirectHops,
                                  int maxRetries,
                                  long initialBackoffMs,
                                  Sleeper sleeper) {
        if (mediaStore == null) {
            throw new IllegalArgumentException("mediaStore must not be null");
        }
        if (transport == null) {
            throw new IllegalArgumentException("transport must not be null");
        }
        this.mediaStore = mediaStore;
        this.transport = transport;
        this.signatureVerifier = signatureVerifier;
        this.maxRedirectHops = Math.max(1, maxRedirectHops);
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoffMs = Math.max(0L, initialBackoffMs);
        this.sleeper = sleeper == null ? Thread::sleep : sleeper;
    }

    /**
     * Downloads, resumes, and verifies an official OS installation image into {@link LocalMediaStore}.
     */
    public DownloadOutcome download(OfficialSourceAdapter.DownloadSpec spec,
                                    String filesystemType,
                                    long freeBytes,
                                    CancellationToken cancellationToken,
                                    ProgressListener progressListener) {
        return download(spec, filesystemType, freeBytes, null, cancellationToken, progressListener);
    }

    public DownloadOutcome download(OfficialSourceAdapter.DownloadSpec spec,
                                    String filesystemType,
                                    long freeBytes,
                                    byte[] detachedSignatureBytes,
                                    CancellationToken cancellationToken,
                                    ProgressListener progressListener) {
        if (spec == null || spec.directDownloadUrl == null || spec.directDownloadUrl.trim().isEmpty()) {
            return new DownloadOutcome(DownloadOutcome.Status.REJECTED_UNSAFE_SOURCE,
                    MediaIntegrityVerifier.VerificationState.PENDING, null, null,
                    "DownloadSpec or URL is missing", false);
        }

        // Strict HTTPS + official domain + direct media file validation
        OfficialSourcePolicy.ValidationResult initialCheck =
                OfficialSourcePolicy.validateOfficialUrl(spec.directDownloadUrl, spec.allowedDomains);
        if (!initialCheck.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(initialCheck.normalizedUrl)) {
            return new DownloadOutcome(DownloadOutcome.Status.REJECTED_UNSAFE_SOURCE,
                    MediaIntegrityVerifier.VerificationState.PENDING, null, null,
                    initialCheck.valid ? "URL is not a direct OS media file" : initialCheck.reason, false);
        }

        // Reuse existing verified local image without re-downloading
        LocalMediaStore.LocalMediaRecord reusable = mediaStore.findReusableVerifiedMedia(
                spec.osId, spec.version, spec.mediaArchitecture, spec.mediaType, spec.expectedSha256);
        if (reusable != null) {
            File file = reusable.localFilePath.isEmpty() ? null : new File(reusable.localFilePath);
            return new DownloadOutcome(DownloadOutcome.Status.REUSED_EXISTING,
                    reusable.signatureState == MediaIntegrityVerifier.SignatureVerificationState.VERIFIED
                            ? MediaIntegrityVerifier.VerificationState.SIGNATURE_VERIFIED
                            : MediaIntegrityVerifier.VerificationState.CHECKSUM_VERIFIED,
                    reusable, file, "Reusing existing verified installation media", false);
        }

        // Prevent duplicate concurrent downloads of the same recordId
        if (!activeDownloads.add(spec.recordId)) {
            return new DownloadOutcome(DownloadOutcome.Status.DUPLICATE_IN_PROGRESS,
                    MediaIntegrityVerifier.VerificationState.DOWNLOADING,
                    mediaStore.getRecord(spec.recordId), null,
                    "Download already in progress for " + spec.recordId, false);
        }

        try {
            File finalFile = mediaStore.resolveSafeMediaFile(spec.fileName);
            File partFile = mediaStore.resolveSafeMediaFile(spec.fileName + ".part");

            // Check storage fit before opening network connection when size is known
            long existingPartial = partFile.isFile() ? partFile.length() : 0L;
            if (spec.expectedSizeBytes > 0) {
                long remaining = Math.max(0L, spec.expectedSizeBytes - existingPartial);
                StorageManager.FitCheckResult totalFit =
                        mediaStore.checkStorageFit(spec.expectedSizeBytes, filesystemType, freeBytes >= 0 ? freeBytes + existingPartial : -1L);
                if (!totalFit.ok) {
                    return new DownloadOutcome(DownloadOutcome.Status.INSUFFICIENT_STORAGE,
                            MediaIntegrityVerifier.VerificationState.PENDING, null, null,
                            totalFit.reason, false);
                }
                if (freeBytes >= 0 && remaining > freeBytes) {
                    return new DownloadOutcome(DownloadOutcome.Status.INSUFFICIENT_STORAGE,
                            MediaIntegrityVerifier.VerificationState.PENDING, null, null,
                            "Insufficient free space for remaining " + remaining + " bytes", false);
                }
            }

            return executeWithRetries(spec, initialCheck.normalizedUrl, finalFile, partFile,
                    filesystemType, freeBytes, detachedSignatureBytes, cancellationToken, progressListener);
        } catch (IOException | SecurityException ex) {
            return new DownloadOutcome(DownloadOutcome.Status.NETWORK_ERROR,
                    MediaIntegrityVerifier.VerificationState.PENDING,
                    mediaStore.getRecord(spec.recordId), null,
                    "Failed preparing local media file: " + ex.getMessage(), false);
        } finally {
            activeDownloads.remove(spec.recordId);
        }
    }

    private DownloadOutcome executeWithRetries(OfficialSourceAdapter.DownloadSpec spec,
                                               String initialUrl,
                                               File finalFile,
                                               File partFile,
                                               String filesystemType,
                                               long freeBytes,
                                               byte[] detachedSignatureBytes,
                                               CancellationToken cancellationToken,
                                               ProgressListener progressListener) {
        LocalMediaStore.LocalMediaRecord prev = mediaStore.getRecord(spec.recordId);
        String savedETag = prev == null ? "" : prev.eTag;
        String savedLastMod = prev == null ? "" : prev.lastModified;
        String currentUrl = initialUrl;
        boolean everResumed = false;
        IOException lastIoError = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            if (isCancelled(cancellationToken)) {
                return cancelOutcome(spec, partFile, savedETag, savedLastMod, currentUrl, everResumed);
            }
            if (attempt > 0 && initialBackoffMs > 0) {
                long delay = initialBackoffMs << Math.min(attempt - 1, 6);
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return cancelOutcome(spec, partFile, savedETag, savedLastMod, currentUrl, everResumed);
                }
            }

            long resumeOffset = partFile.isFile() ? partFile.length() : 0L;
            boolean tryResume = resumeOffset > 0;
            String lastError = null;
            boolean retryable = false;

            Map<String, String> headers = new HashMap<>();
            if (tryResume) {
                headers.put("Range", "bytes=" + resumeOffset + "-");
                if (!savedETag.isEmpty()) {
                    headers.put("If-Range", savedETag);
                } else if (!savedLastMod.isEmpty()) {
                    headers.put("If-Range", savedLastMod);
                }
            }

            StreamResponse resp = null;
            try {
                RedirectOpenResult opened = openWithSafeRedirects(currentUrl, spec.allowedDomains, headers);
                if (!opened.ok) {
                    if (opened.securityRejected) {
                        return new DownloadOutcome(DownloadOutcome.Status.REJECTED_UNSAFE_SOURCE,
                                MediaIntegrityVerifier.VerificationState.PENDING,
                                mediaStore.getRecord(spec.recordId), null,
                                opened.reason, everResumed);
                    }
                    lastIoError = new IOException(opened.reason);
                    retryable = true;
                    continue;
                }
                currentUrl = opened.finalUrl;
                resp = opened.response;

                if (resp.statusCode == 416) {
                    // Range Not Satisfiable — safely discard stale partial and restart from 0
                    deleteQuietly(partFile);
                    savedETag = "";
                    savedLastMod = "";
                    retryable = true;
                    lastIoError = new IOException("HTTP 416 Range Not Satisfiable; restarting from byte 0");
                    continue;
                }
                if (resp.statusCode >= 500) {
                    retryable = true;
                    lastIoError = new IOException("Server returned HTTP " + resp.statusCode);
                    continue;
                }
                if (resp.statusCode != 200 && resp.statusCode != 206) {
                    return new DownloadOutcome(DownloadOutcome.Status.NETWORK_ERROR,
                            MediaIntegrityVerifier.VerificationState.PENDING,
                            mediaStore.getRecord(spec.recordId), null,
                            "Unexpected HTTP status " + resp.statusCode + " from official source", everResumed);
                }

                boolean appendMode = false;
                long expectedTotal = spec.expectedSizeBytes;
                String respETag = resp.eTag;
                String respLastMod = resp.lastModified;

                if (resp.statusCode == 206) {
                    boolean validatorMatches = validatorsCompatible(savedETag, respETag, savedLastMod, respLastMod);
                    long[] rangeInfo = parseContentRange(resp.contentRange);
                    if (tryResume && validatorMatches && rangeInfo != null && rangeInfo[0] == resumeOffset) {
                        appendMode = true;
                        everResumed = true;
                        if (rangeInfo[2] > 0) {
                            expectedTotal = rangeInfo[2];
                        }
                    } else {
                        // Server returned incompatible range or changed resource -> restart cleanly from 0
                        deleteQuietly(partFile);
                        resumeOffset = 0L;
                        savedETag = "";
                        savedLastMod = "";
                        retryable = true;
                        lastIoError = new IOException("Remote resource or Content-Range changed during resume; restarting");
                        continue;
                    }
                } else {
                    // 200 OK -> server ignored Range or fresh download; overwrite safely from 0
                    resumeOffset = 0L;
                    if (resp.contentLength > 0) {
                        expectedTotal = resp.contentLength;
                    }
                }

                // Re-check storage with server-reported Content-Length / total size
                if (expectedTotal > 0) {
                    long availableIncludingExisting = freeBytes >= 0 ? freeBytes + resumeOffset : -1L;
                    StorageManager.FitCheckResult fit =
                            mediaStore.checkStorageFit(expectedTotal, filesystemType, availableIncludingExisting);
                    if (!fit.ok) {
                        return new DownloadOutcome(DownloadOutcome.Status.INSUFFICIENT_STORAGE,
                                MediaIntegrityVerifier.VerificationState.PENDING,
                                mediaStore.getRecord(spec.recordId), null,
                                fit.reason, everResumed);
                    }
                }

                if (!respETag.isEmpty()) savedETag = respETag;
                if (!respLastMod.isEmpty()) savedLastMod = respLastMod;

                if (resp.bodyStream == null) {
                    lastIoError = new IOException("Empty response body stream");
                    retryable = true;
                    continue;
                }

                long totalWritten = appendMode ? resumeOffset : 0L;
                persistRecordSafe(spec, finalFile, partFile, totalWritten, expectedTotal,
                        resp.supportsRanges(), savedETag, savedLastMod, currentUrl,
                        LocalMediaStore.DownloadState.DOWNLOADING_PARTIAL, "",
                        MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE);

                try (FileOutputStream out = new FileOutputStream(partFile, appendMode)) {
                    byte[] buffer = new byte[STREAM_BUFFER_BYTES];
                    int read;
                    while ((read = resp.bodyStream.read(buffer)) != -1) {
                        if (isCancelled(cancellationToken)) {
                            out.flush();
                            out.getFD().sync();
                            return cancelOutcome(spec, partFile, savedETag, savedLastMod, currentUrl, everResumed);
                        }
                        totalWritten += read;
                        if (StorageManager.isFat32Family(filesystemType)
                                && totalWritten > StorageManager.FAT32_MAX_FILE_SIZE) {
                            deleteQuietly(partFile);
                            return new DownloadOutcome(DownloadOutcome.Status.INSUFFICIENT_STORAGE,
                                    MediaIntegrityVerifier.VerificationState.PENDING,
                                    mediaStore.getRecord(spec.recordId), null,
                                    "Stream exceeded FAT32 4 GiB - 1 file size limit", everResumed);
                        }
                        out.write(buffer, 0, read);
                        if (progressListener != null) {
                            progressListener.onProgress(new DownloadProgress(
                                    spec.recordId, totalWritten, expectedTotal, everResumed, attempt,
                                    MediaIntegrityVerifier.VerificationState.DOWNLOADING));
                        }
                    }
                    out.flush();
                    out.getFD().sync();
                }

                if (expectedTotal > 0 && totalWritten != expectedTotal) {
                    persistRecordSafe(spec, finalFile, partFile, totalWritten, expectedTotal,
                            resp.supportsRanges(), savedETag, savedLastMod, currentUrl,
                            LocalMediaStore.DownloadState.DOWNLOADING_PARTIAL, "",
                            MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE);
                    lastError = "Incomplete download: got " + totalWritten + " of " + expectedTotal + " bytes";
                    lastIoError = new IOException(lastError);
                    retryable = true;
                    continue;
                }

                return finalizeAndVerify(spec, finalFile, partFile, totalWritten, expectedTotal,
                        resp.supportsRanges(), savedETag, savedLastMod, currentUrl,
                        detachedSignatureBytes, everResumed);
            } catch (IOException ex) {
                lastIoError = ex;
                retryable = true;
                long partialLen = partFile.isFile() ? partFile.length() : 0L;
                persistRecordSafe(spec, finalFile, partFile, partialLen, spec.expectedSizeBytes,
                        true, savedETag, savedLastMod, currentUrl,
                        LocalMediaStore.DownloadState.DOWNLOADING_PARTIAL, "",
                        MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE);
            } finally {
                if (resp != null) {
                    resp.close();
                }
            }

            if (!retryable) {
                break;
            }
        }

        String msg = lastIoError == null ? "Download failed" : lastIoError.getMessage();
        return new DownloadOutcome(DownloadOutcome.Status.NETWORK_ERROR,
                MediaIntegrityVerifier.VerificationState.PENDING,
                mediaStore.getRecord(spec.recordId), null, msg, everResumed);
    }

    private DownloadOutcome finalizeAndVerify(OfficialSourceAdapter.DownloadSpec spec,
                                              File finalFile,
                                              File partFile,
                                              long totalWritten,
                                              long expectedTotal,
                                              boolean supportsRange,
                                              String eTag,
                                              String lastModified,
                                              String finalUrl,
                                              byte[] detachedSignatureBytes,
                                              boolean resumed) {
        boolean hasChecksum = MediaIntegrityVerifier.isValidSha256Hex(spec.expectedSha256)
                || MediaIntegrityVerifier.isValidSha512Hex(spec.expectedSha512);

        if (!hasChecksum) {
            // Do NOT silently promote to VERIFIED_READY when no official checksum exists
            if (!replaceAtomically(partFile, finalFile)) {
                return new DownloadOutcome(DownloadOutcome.Status.NETWORK_ERROR,
                        MediaIntegrityVerifier.VerificationState.VERIFICATION_UNAVAILABLE,
                        mediaStore.getRecord(spec.recordId), null,
                        "Failed atomic rename of unverified media", resumed);
            }
            LocalMediaStore.LocalMediaRecord rec = persistRecordSafe(spec, finalFile, new File(""),
                    totalWritten, expectedTotal, supportsRange, eTag, lastModified, finalUrl,
                    LocalMediaStore.DownloadState.DOWNLOADED_UNVERIFIED, "",
                    MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE);
            return new DownloadOutcome(DownloadOutcome.Status.DOWNLOADED_UNVERIFIED,
                    MediaIntegrityVerifier.VerificationState.VERIFICATION_UNAVAILABLE,
                    rec, finalFile,
                    "Official checksum unavailable; downloaded media NOT marked verified or install-ready.",
                    resumed);
        }

        // Verify checksum on isolated .part file BEFORE promoting via atomic rename
        MediaIntegrityVerifier.ChecksumVerificationResult check = MediaIntegrityVerifier.verifyFileChecksums(
                partFile, spec.expectedSha256, spec.expectedSha512, spec.signatureInfo);
        if (!check.verified) {
            deleteQuietly(partFile);
            LocalMediaStore.LocalMediaRecord rec = persistRecordSafe(spec, finalFile, partFile,
                    0L, expectedTotal, supportsRange, eTag, lastModified, finalUrl,
                    LocalMediaStore.DownloadState.CORRUPTED, "", check.signatureState);
            return new DownloadOutcome(DownloadOutcome.Status.CHECKSUM_FAILED,
                    MediaIntegrityVerifier.VerificationState.VERIFICATION_FAILED,
                    rec, null, "Checksum verification failed (" + check.message + "); corrupt file deleted.", resumed);
        }

        // Optional detached digital-signature verification hook
        MediaIntegrityVerifier.SignatureVerificationState sigState = check.signatureState;
        if (signatureVerifier != null && detachedSignatureBytes != null && detachedSignatureBytes.length > 0) {
            sigState = signatureVerifier.verifyDetachedSignature(partFile, detachedSignatureBytes, spec.signatureInfo);
            if (sigState == MediaIntegrityVerifier.SignatureVerificationState.INVALID) {
                deleteQuietly(partFile);
                LocalMediaStore.LocalMediaRecord rec = persistRecordSafe(spec, finalFile, partFile,
                        0L, expectedTotal, supportsRange, eTag, lastModified, finalUrl,
                        LocalMediaStore.DownloadState.CORRUPTED, "", sigState);
                return new DownloadOutcome(DownloadOutcome.Status.SIGNATURE_FAILED,
                        MediaIntegrityVerifier.VerificationState.VERIFICATION_FAILED,
                        rec, null, "Digital signature verification failed; file deleted.", resumed);
            }
        }

        String verifiedSha256 = "SHA-256".equals(check.algorithm) ? check.actualHex : "";
        if (!MediaIntegrityVerifier.isValidSha256Hex(verifiedSha256)) {
            try {
                verifiedSha256 = MediaIntegrityVerifier.computeFileDigest(partFile, "SHA-256");
            } catch (IOException ex) {
                deleteQuietly(partFile);
                return new DownloadOutcome(DownloadOutcome.Status.CHECKSUM_FAILED,
                        MediaIntegrityVerifier.VerificationState.VERIFICATION_FAILED,
                        mediaStore.getRecord(spec.recordId), null,
                        "Failed computing final SHA-256 digest: " + ex.getMessage(), resumed);
            }
        }

        if (!replaceAtomically(partFile, finalFile)) {
            return new DownloadOutcome(DownloadOutcome.Status.NETWORK_ERROR,
                    MediaIntegrityVerifier.VerificationState.DOWNLOADED,
                    mediaStore.getRecord(spec.recordId), null,
                    "Atomic rename failed after verification", resumed);
        }

        LocalMediaStore.LocalMediaRecord committed = persistRecordSafe(spec, finalFile, new File(""),
                totalWritten, expectedTotal, supportsRange, eTag, lastModified, finalUrl,
                LocalMediaStore.DownloadState.VERIFIED_READY, verifiedSha256, sigState);

        MediaIntegrityVerifier.VerificationState finalVState =
                sigState == MediaIntegrityVerifier.SignatureVerificationState.VERIFIED
                        ? MediaIntegrityVerifier.VerificationState.SIGNATURE_VERIFIED
                        : MediaIntegrityVerifier.VerificationState.CHECKSUM_VERIFIED;

        return new DownloadOutcome(DownloadOutcome.Status.VERIFIED_COMPLETE,
                finalVState, committed, finalFile,
                finalVState == MediaIntegrityVerifier.VerificationState.SIGNATURE_VERIFIED
                        ? "Download complete, checksum and signature verified."
                        : "Download complete and checksum verified.",
                resumed);
    }

    private DownloadOutcome cancelOutcome(OfficialSourceAdapter.DownloadSpec spec,
                                          File partFile,
                                          String eTag,
                                          String lastMod,
                                          String url,
                                          boolean resumed) {
        long partialBytes = partFile.isFile() ? partFile.length() : 0L;
        LocalMediaStore.LocalMediaRecord rec = persistRecordSafe(spec, new File(""), partFile,
                partialBytes, spec.expectedSizeBytes, true, eTag, lastMod, url,
                partialBytes > 0 ? LocalMediaStore.DownloadState.DOWNLOADING_PARTIAL : LocalMediaStore.DownloadState.NOT_DOWNLOADED,
                "", MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE);
        return new DownloadOutcome(DownloadOutcome.Status.CANCELLED,
                MediaIntegrityVerifier.VerificationState.PENDING,
                rec, null, "Download cancelled by user", resumed);
    }

    private RedirectOpenResult openWithSafeRedirects(String initialUrl,
                                                     Set<String> allowedDomains,
                                                     Map<String, String> headers) {
        OfficialSourcePolicy.ValidationResult check =
                OfficialSourcePolicy.validateOfficialUrl(initialUrl, allowedDomains);
        if (!check.valid) {
            return RedirectOpenResult.securityFail(check.reason);
        }
        String url = check.normalizedUrl;
        for (int hop = 0; hop <= maxRedirectHops; hop++) {
            StreamResponse resp;
            try {
                resp = transport.open(url, headers);
            } catch (IOException ex) {
                return RedirectOpenResult.ioFail("Transport error: " + ex.getMessage());
            }
            if (resp == null) {
                return RedirectOpenResult.ioFail("Transport returned null response");
            }
            if (resp.isRedirect()) {
                String loc = resp.locationHeader;
                resp.close();
                OfficialSourcePolicy.ValidationResult next =
                        OfficialSourcePolicy.validateRedirect(url, loc, allowedDomains, hop, maxRedirectHops);
                if (!next.valid) {
                    return RedirectOpenResult.securityFail("Redirect rejected: " + next.reason);
                }
                url = next.normalizedUrl;
                continue;
            }
            return RedirectOpenResult.ok(url, resp);
        }
        return RedirectOpenResult.securityFail("Maximum redirect hops exceeded (" + maxRedirectHops + ")");
    }

    private static final class RedirectOpenResult {
        final boolean ok;
        final boolean securityRejected;
        final String finalUrl;
        final StreamResponse response;
        final String reason;

        private RedirectOpenResult(boolean ok, boolean securityRejected, String finalUrl,
                                   StreamResponse response, String reason) {
            this.ok = ok;
            this.securityRejected = securityRejected;
            this.finalUrl = finalUrl;
            this.response = response;
            this.reason = reason;
        }

        static RedirectOpenResult ok(String url, StreamResponse resp) {
            return new RedirectOpenResult(true, false, url, resp, "OK");
        }

        static RedirectOpenResult securityFail(String reason) {
            return new RedirectOpenResult(false, true, "", null, reason);
        }

        static RedirectOpenResult ioFail(String reason) {
            return new RedirectOpenResult(false, false, "", null, reason);
        }
    }

    private LocalMediaStore.LocalMediaRecord persistRecord(OfficialSourceAdapter.DownloadSpec spec,
                                                           File finalFile,
                                                           File partFile,
                                                           long bytesDownloaded,
                                                           long expectedTotalBytes,
                                                           boolean supportsRange,
                                                           String eTag,
                                                           String lastModified,
                                                           String sourceUrl,
                                                           LocalMediaStore.DownloadState state,
                                                           String verifiedSha256,
                                                           MediaIntegrityVerifier.SignatureVerificationState sigState)
            throws IOException, JSONException {
        LocalMediaStore.LocalMediaRecord rec = new LocalMediaStore.LocalMediaRecord(
                spec.recordId, spec.osId, spec.version, spec.mediaArchitecture, spec.mediaType,
                spec.fileName, LocalMediaStore.StorageType.APP_PRIVATE_FILE,
                finalFile == null ? "" : finalFile.getPath(),
                "",
                partFile == null ? "" : partFile.getPath(),
                bytesDownloaded, expectedTotalBytes, supportsRange, eTag, lastModified, sourceUrl,
                spec.expectedSha256, spec.expectedSha512, verifiedSha256,
                state, sigState, System.currentTimeMillis()
        );
        mediaStore.putRecord(rec);
        mediaStore.save();
        return rec;
    }

    private LocalMediaStore.LocalMediaRecord persistRecordSafe(OfficialSourceAdapter.DownloadSpec spec,
                                                               File finalFile,
                                                               File partFile,
                                                               long bytesDownloaded,
                                                               long expectedTotalBytes,
                                                               boolean supportsRange,
                                                               String eTag,
                                                               String lastModified,
                                                               String sourceUrl,
                                                               LocalMediaStore.DownloadState state,
                                                               String verifiedSha256,
                                                               MediaIntegrityVerifier.SignatureVerificationState sigState) {
        try {
            return persistRecord(spec, finalFile, partFile, bytesDownloaded, expectedTotalBytes,
                    supportsRange, eTag, lastModified, sourceUrl, state, verifiedSha256, sigState);
        } catch (IOException | JSONException ignore) {
            return mediaStore.getRecord(spec.recordId);
        }
    }

    static boolean validatorsCompatible(String savedETag, String respETag, String savedLastMod, String respLastMod) {
        if (savedETag != null && !savedETag.isEmpty() && respETag != null && !respETag.isEmpty()) {
            return savedETag.equals(respETag);
        }
        if (savedLastMod != null && !savedLastMod.isEmpty() && respLastMod != null && !respLastMod.isEmpty()) {
            return savedLastMod.equals(respLastMod);
        }
        return true;
    }

    /** Parses {@code bytes <start>-<end>/<total|*>}. Returns {start, end, total(-1 if unknown)} or null. */
    static long[] parseContentRange(String header) {
        if (header == null || header.trim().isEmpty()) {
            return null;
        }
        String h = header.trim().toLowerCase(Locale.US);
        if (!h.startsWith("bytes ")) {
            return null;
        }
        String rest = h.substring(6).trim();
        int slash = rest.indexOf('/');
        int dash = rest.indexOf('-');
        if (slash <= 0 || dash <= 0 || dash > slash) {
            return null;
        }
        try {
            long start = Long.parseLong(rest.substring(0, dash).trim());
            long end = Long.parseLong(rest.substring(dash + 1, slash).trim());
            String totalStr = rest.substring(slash + 1).trim();
            long total = "*".equals(totalStr) ? -1L : Long.parseLong(totalStr);
            if (start < 0 || end < start) {
                return null;
            }
            return new long[]{start, end, total};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean isCancelled(CancellationToken token) {
        return token != null && token.isCancelled();
    }

    private static boolean replaceAtomically(File src, File dst) {
        if (dst.exists() && !dst.delete()) {
            return false;
        }
        return src.renameTo(dst);
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    /**
     * Production HTTPS streaming transport with automatic redirects disabled.
     */
    public static final class StrictHttpsStreamTransport implements HttpStreamTransport {
        @Override
        public StreamResponse open(String httpsUrl, Map<String, String> requestHeaders) throws IOException {
            HttpURLConnection conn = (HttpURLConnection) new URL(httpsUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(DEFAULT_READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            if (requestHeaders != null) {
                for (Map.Entry<String, String> e : requestHeaders.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            int code = conn.getResponseCode();
            String loc = conn.getHeaderField("Location");
            String eTag = conn.getHeaderField("ETag");
            String lastMod = conn.getHeaderField("Last-Modified");
            String contentRange = conn.getHeaderField("Content-Range");
            String acceptRanges = conn.getHeaderField("Accept-Ranges");
            long len = conn.getContentLengthLong();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : null;
            return new StreamResponse(code, loc, eTag, lastMod, contentRange, acceptRanges, len, stream, conn::disconnect);
        }
    }
}
