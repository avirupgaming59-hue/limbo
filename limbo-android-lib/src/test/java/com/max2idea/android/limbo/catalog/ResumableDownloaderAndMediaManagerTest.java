/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 2 unit tests covering ResumableIsoDownloader and LocalMediaManager:
 * Range resume (206), 200 safe restart, ETag mismatch restart, redirects,
 * retry/backoff, cancellation, duplicate prevention, FAT32/storage limits,
 * checksum verification, corrupt deletion, missing-checksum safety, signature
 * verifier hook, verified reuse across VMs, usage locks, reconciliation, and SAF edge cases.
 */
public class ResumableDownloaderAndMediaManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ISO_URL =
            "https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/debian-13.8.0-arm64-netinst.iso";
    private static final Set<String> DEBIAN_DOMAINS = Collections.singleton("debian.org");

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static OfficialSourceAdapter.DownloadSpec specFor(byte[] payload, String sha256Hex, long expectedSize) {
        return new OfficialSourceAdapter.DownloadSpec(
                "debian_13.8.0_arm64_iso", "debian", "Debian", "13.8.0",
                OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.INSTALLER_ISO,
                ISO_URL, "debian-13.8.0-arm64-netinst.iso",
                expectedSize, sha256Hex, "", "",
                new OsCatalogModels.SignatureInfo("PGP", ISO_URL + ".sign", "", ""),
                DEBIAN_DOMAINS
        );
    }

    private static ResumableIsoDownloader.StreamResponse okStream(byte[] bytes, String eTag) {
        return new ResumableIsoDownloader.StreamResponse(
                200, "", eTag, "Wed, 01 Dec 2026 00:00:00 GMT", "", "bytes",
                bytes.length, new ByteArrayInputStream(bytes), null);
    }

    private static byte[] readAll(File f) throws Exception {
        byte[] out = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int off = 0;
            while (off < out.length) {
                int r = in.read(out, off, out.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        return out;
    }

    @Test
    public void testResume206WithMatchingETagAndAtomicFinalize() throws Exception {
        byte[] payload = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-ISO-FIXTURE".getBytes(StandardCharsets.UTF_8);
        String expectedHash = sha256(payload);
        LocalMediaStore store = new LocalMediaStore(tmp.newFolder("media"));
        File part = store.resolveSafeMediaFile("debian-13.8.0-arm64-netinst.iso.part");
        int split = 16;
        try (FileOutputStream fos = new FileOutputStream(part)) {
            fos.write(payload, 0, split);
        }
        store.putRecord(new LocalMediaStore.LocalMediaRecord(
                "debian_13.8.0_arm64_iso", "debian", "13.8.0",
                OsCatalogModels.CpuArch.ARM64, OsCatalogModels.MediaType.INSTALLER_ISO,
                "debian-13.8.0-arm64-netinst.iso", LocalMediaStore.StorageType.APP_PRIVATE_FILE,
                "", "", part.getPath(), split, payload.length, true, "\"etag-v1\"", "",
                ISO_URL, expectedHash, "", "", LocalMediaStore.DownloadState.DOWNLOADING_PARTIAL,
                MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE, 100L));
        store.save();

        AtomicInteger calls = new AtomicInteger();
        ResumableIsoDownloader downloader = new ResumableIsoDownloader(store, (url, headers) -> {
            calls.incrementAndGet();
            assertEquals("bytes=" + split + "-", headers.get("Range"));
            assertEquals("\"etag-v1\"", headers.get("If-Range"));
            byte[] tail = Arrays.copyOfRange(payload, split, payload.length);
            return new ResumableIsoDownloader.StreamResponse(
                    206, "", "\"etag-v1\"", "", "bytes " + split + "-" + (payload.length - 1) + "/" + payload.length,
                    "bytes", tail.length, new ByteArrayInputStream(tail), null);
        });

        ResumableIsoDownloader.DownloadOutcome outcome = downloader.download(
                specFor(payload, expectedHash, payload.length), "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.VERIFIED_COMPLETE, outcome.status);
        assertTrue(outcome.resumed);
        assertTrue(outcome.isReadyForInstall());
        assertEquals(1, calls.get());
        assertFalse(part.exists());
        assertArrayEquals(payload, readAll(outcome.finalFile));
    }

    @Test
    public void test200SafeRestartAndETagMismatchRestart() throws Exception {
        byte[] payload = "COMPLETE-FRESH-PAYLOAD-FOR-RESTART-TEST".getBytes(StandardCharsets.UTF_8);
        String expectedHash = sha256(payload);
        LocalMediaStore store = new LocalMediaStore(tmp.newFolder("media200"));
        File part = store.resolveSafeMediaFile("debian-13.8.0-arm64-netinst.iso.part");
        try (FileOutputStream fos = new FileOutputStream(part)) {
            fos.write("STALE-PART".getBytes(StandardCharsets.UTF_8));
        }

        // First test: server returns 200 OK instead of 206 -> overwrites safely
        ResumableIsoDownloader dl200 = new ResumableIsoDownloader(store, (u, h) -> okStream(payload, "\"e2\""));
        ResumableIsoDownloader.DownloadOutcome out200 = dl200.download(
                specFor(payload, expectedHash, payload.length), "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.VERIFIED_COMPLETE, out200.status);
        assertFalse(out200.resumed);
        assertArrayEquals(payload, readAll(out200.finalFile));

        // Second test: server returns 206 with mismatched ETag -> discards stale partial, retries from 0
        LocalMediaStore storeEtag = new LocalMediaStore(tmp.newFolder("mediaEtag"));
        File part2 = storeEtag.resolveSafeMediaFile("debian-13.8.0-arm64-netinst.iso.part");
        try (FileOutputStream fos = new FileOutputStream(part2)) {
            fos.write("OLD".getBytes(StandardCharsets.UTF_8));
        }
        storeEtag.putRecord(new LocalMediaStore.LocalMediaRecord(
                "debian_13.8.0_arm64_iso", "debian", "13.8.0",
                OsCatalogModels.CpuArch.ARM64, OsCatalogModels.MediaType.INSTALLER_ISO,
                "debian-13.8.0-arm64-netinst.iso", LocalMediaStore.StorageType.APP_PRIVATE_FILE,
                "", "", part2.getPath(), 3, payload.length, true, "\"old-etag\"", "",
                ISO_URL, expectedHash, "", "", LocalMediaStore.DownloadState.DOWNLOADING_PARTIAL,
                MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE, 100L));

        AtomicInteger attempt = new AtomicInteger();
        ResumableIsoDownloader dlEtag = new ResumableIsoDownloader(storeEtag, (u, h) -> {
            if (attempt.incrementAndGet() == 1) {
                return new ResumableIsoDownloader.StreamResponse(
                        206, "", "\"new-etag\"", "", "bytes 3-" + (payload.length - 1) + "/" + payload.length,
                        "bytes", payload.length - 3,
                        new ByteArrayInputStream(Arrays.copyOfRange(payload, 3, payload.length)), null);
            }
            assertNull(h.get("Range"));
            return okStream(payload, "\"new-etag\"");
        }, null, 5, 2, 0L, ms -> { });
        ResumableIsoDownloader.DownloadOutcome outEtag = dlEtag.download(
                specFor(payload, expectedHash, payload.length), "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.VERIFIED_COMPLETE, outEtag.status);
        assertEquals(2, attempt.get());
    }

    @Test
    public void testCorruptChecksumDeletedAndMissingChecksumNotPromoted() throws Exception {
        byte[] payload = "VALID-ISO-BYTES".getBytes(StandardCharsets.UTF_8);
        String wrongHash = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        LocalMediaStore store = new LocalMediaStore(tmp.newFolder("mediaVerify"));

        // Corrupt checksum MUST fail & delete file
        ResumableIsoDownloader dlBad = new ResumableIsoDownloader(store, (u, h) -> okStream(payload, "\"e\""));
        ResumableIsoDownloader.DownloadOutcome badOut = dlBad.download(
                specFor(payload, wrongHash, payload.length), "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.CHECKSUM_FAILED, badOut.status);
        assertEquals(MediaIntegrityVerifier.VerificationState.VERIFICATION_FAILED, badOut.verificationState);
        assertFalse(badOut.isReadyForInstall());
        assertFalse(store.resolveSafeMediaFile("debian-13.8.0-arm64-netinst.iso").exists());
        assertFalse(store.resolveSafeMediaFile("debian-13.8.0-arm64-netinst.iso.part").exists());

        // Missing checksum MUST NOT silently promote to VERIFIED_READY
        LocalMediaStore storeNoSum = new LocalMediaStore(tmp.newFolder("mediaNoSum"));
        ResumableIsoDownloader dlNoSum = new ResumableIsoDownloader(storeNoSum, (u, h) -> okStream(payload, "\"e\""));
        ResumableIsoDownloader.DownloadOutcome noSumOut = dlNoSum.download(
                specFor(payload, "", payload.length), "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.DOWNLOADED_UNVERIFIED, noSumOut.status);
        assertEquals(MediaIntegrityVerifier.VerificationState.VERIFICATION_UNAVAILABLE, noSumOut.verificationState);
        assertFalse(noSumOut.isReadyForInstall());
    }

    @Test
    public void testSignatureVerifierHookRetryCancellationAndStorageChecks() throws Exception {
        byte[] payload = "SIGNED-ISO-CONTENT".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(payload);
        LocalMediaStore store = new LocalMediaStore(tmp.newFolder("mediaSig"));

        // Signature valid -> SIGNATURE_VERIFIED
        MediaIntegrityVerifier.SignatureVerifier goodSig = (f, sig, info) ->
                MediaIntegrityVerifier.SignatureVerificationState.VERIFIED;
        ResumableIsoDownloader dlSigOk = new ResumableIsoDownloader(store, (u, h) -> okStream(payload, "\"s\""),
                goodSig, 5, 1, 0L, ms -> { });
        ResumableIsoDownloader.DownloadOutcome sigOk = dlSigOk.download(
                specFor(payload, hash, payload.length), "ext4", 10_000_000L, new byte[]{1, 2, 3}, null, null);
        assertEquals(MediaIntegrityVerifier.VerificationState.SIGNATURE_VERIFIED, sigOk.verificationState);

        // Signature invalid -> deleted & SIGNATURE_FAILED
        LocalMediaStore storeBadSig = new LocalMediaStore(tmp.newFolder("mediaBadSig"));
        MediaIntegrityVerifier.SignatureVerifier badSig = (f, sig, info) ->
                MediaIntegrityVerifier.SignatureVerificationState.INVALID;
        ResumableIsoDownloader dlSigBad = new ResumableIsoDownloader(storeBadSig, (u, h) -> okStream(payload, "\"s\""),
                badSig, 5, 1, 0L, ms -> { });
        ResumableIsoDownloader.DownloadOutcome sigBad = dlSigBad.download(
                specFor(payload, hash, payload.length), "ext4", 10_000_000L, new byte[]{9}, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.SIGNATURE_FAILED, sigBad.status);

        // Retry on transient 503 succeeds on attempt 2
        LocalMediaStore storeRetry = new LocalMediaStore(tmp.newFolder("mediaRetry"));
        AtomicInteger tries = new AtomicInteger();
        ResumableIsoDownloader dlRetry = new ResumableIsoDownloader(storeRetry, (u, h) -> {
            if (tries.incrementAndGet() == 1) {
                return new ResumableIsoDownloader.StreamResponse(503, "", "", "", "", "", -1, null, null);
            }
            return okStream(payload, "\"r\"");
        }, null, 5, 2, 0L, ms -> { });
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.VERIFIED_COMPLETE,
                dlRetry.download(specFor(payload, hash, payload.length), "ext4", 10_000_000L, null, null).status);
        assertEquals(2, tries.get());

        // Cancellation
        ResumableIsoDownloader.SimpleCancellationToken cancel = new ResumableIsoDownloader.SimpleCancellationToken();
        cancel.cancel();
        LocalMediaStore storeCancel = new LocalMediaStore(tmp.newFolder("mediaCancel"));
        ResumableIsoDownloader dlCancel = new ResumableIsoDownloader(storeCancel, (u, h) -> okStream(payload, "\"c\""));
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.CANCELLED,
                dlCancel.download(specFor(payload, hash, payload.length), "ext4", 10_000_000L, cancel, null).status);

        // FAT32 > 4 GiB - 1 rejected before network call
        ResumableIsoDownloader dlFat = new ResumableIsoDownloader(storeCancel, (u, h) -> {
            throw new IOException("Should not open network for oversized FAT32 ISO");
        });
        long overFat32 = 4294967296L;
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.INSUFFICIENT_STORAGE,
                dlFat.download(specFor(payload, hash, overFat32), "vfat", overFat32 + 1000L, null, null).status);

        // Unsafe redirect rejected
        ResumableIsoDownloader dlRedir = new ResumableIsoDownloader(storeCancel, (u, h) ->
                new ResumableIsoDownloader.StreamResponse(302, "http://cdimage.debian.org/downgrade.iso", "", "", "", "", -1, null, null));
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.REJECTED_UNSAFE_SOURCE,
                dlRedir.download(specFor(payload, hash, payload.length), "ext4", 10_000_000L, null, null).status);
    }

    @Test
    public void testMediaReuseAcrossVmsUsageLocksReconciliationAndSafEdgeCases() throws Exception {
        byte[] payload = "REUSABLE-ISO-FOR-TWO-VMS".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(payload);
        LocalMediaStore store = new LocalMediaStore(tmp.newFolder("mediaMgr"));
        ResumableIsoDownloader dl = new ResumableIsoDownloader(store, (u, h) -> okStream(payload, "\"v1\""));
        OfficialSourceAdapter.DownloadSpec spec = specFor(payload, hash, payload.length);

        ResumableIsoDownloader.DownloadOutcome first = dl.download(spec, "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.VERIFIED_COMPLETE, first.status);

        // Second download call reuses existing verified media without hitting transport
        ResumableIsoDownloader.DownloadOutcome second = dl.download(spec, "ext4", 10_000_000L, null, null);
        assertEquals(ResumableIsoDownloader.DownloadOutcome.Status.REUSED_EXISTING, second.status);

        LocalMediaManager mgr = new LocalMediaManager(store, new FakeSafFacade());
        LocalMediaStore.LocalMediaRecord reusable = mgr.findOrValidateReusableMedia(
                "debian", "13.8.0", OsCatalogModels.CpuArch.ARM64, OsCatalogModels.MediaType.INSTALLER_ISO, hash, true);
        assertNotNull(reusable);

        // Two VM profiles lock the same verified ISO
        mgr.acquireUsage(reusable.recordId, "vm-one");
        mgr.acquireUsage(reusable.recordId, "vm-two");
        assertFalse(mgr.deleteUnusedMedia(reusable.recordId).deleted);
        mgr.releaseUsage(reusable.recordId, "vm-one");
        assertFalse(mgr.deleteUnusedMedia(reusable.recordId).deleted);
        mgr.releaseUsage(reusable.recordId, "vm-two");
        assertTrue(mgr.deleteUnusedMedia(reusable.recordId).deleted);
        assertFalse(first.finalFile.exists());

        // Missing file reconciliation
        File gone = store.resolveSafeMediaFile("missing.iso");
        store.putRecord(new LocalMediaStore.LocalMediaRecord(
                "missing_rec", "alpine", "3.25", OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.INSTALLER_ISO, "missing.iso",
                LocalMediaStore.StorageType.APP_PRIVATE_FILE, gone.getPath(), "", "",
                100, 100, false, "", "", "", hash, "", hash,
                LocalMediaStore.DownloadState.VERIFIED_READY,
                MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE, 100L));
        LocalMediaManager.ReconciliationReport report = mgr.reconcileAll();
        assertEquals(1, report.markedMissing);
        assertEquals(LocalMediaStore.DownloadState.MISSING, store.getRecord("missing_rec").state);

        // SAF revoked permission, disconnected card, and valid destination
        FakeSafFacade saf = new FakeSafFacade();
        LocalMediaManager safMgr = new LocalMediaManager(store, saf);
        assertFalse(safMgr.prepareSafDestination("content://revoked/tree", "test.iso", 1024).ok);
        saf.granted.add("content://sdcard/tree");
        assertFalse(safMgr.prepareSafDestination("content://sdcard/tree", "test.iso", 1024).ok);
        saf.accessible.add("content://sdcard/tree");
        saf.freeBytes = 500;
        assertFalse(safMgr.prepareSafDestination("content://sdcard/tree", "test.iso", 1024).ok);
        saf.freeBytes = 5000;
        LocalMediaManager.SafResult okSaf = safMgr.prepareSafDestination("content://sdcard/tree", "test.iso", 1024);
        assertTrue(okSaf.ok);
        assertTrue(okSaf.documentUri.startsWith("content://sdcard/doc/"));
    }

    private static final class FakeSafFacade implements LocalMediaManager.SafAccessFacade {
        final Set<String> granted = new HashSet<>();
        final Set<String> accessible = new HashSet<>();
        long freeBytes = 1_000_000L;

        @Override
        public void takePersistableTreePermission(String treeUriString) {
            granted.add(treeUriString);
        }

        @Override
        public boolean hasPersistedReadWritePermission(String treeUriString) {
            return granted.contains(treeUriString);
        }

        @Override
        public boolean isTreeAccessible(String treeUriString) {
            return accessible.contains(treeUriString);
        }

        @Override
        public long getAvailableBytes(String treeUriString) {
            return freeBytes;
        }

        @Override
        public String createTargetDocument(String treeUriString, String mimeType, String safeFileName) {
            return treeUriString.replace("/tree", "/doc/") + safeFileName;
        }

        @Override
        public OutputStream openOutputStream(String documentUriString) throws IOException {
            return new java.io.ByteArrayOutputStream();
        }
    }
}
