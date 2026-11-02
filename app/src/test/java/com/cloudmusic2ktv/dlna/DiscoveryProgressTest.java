package com.cloudmusic2ktv.dlna;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DiscoveryProgressTest {
    @Test public void fastDeviceAppearsBeforeSlowDescriptionFinishesAndDuplicatesAreMerged() throws Exception {
        CountDownLatch slowRequested = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        List<List<DlnaRenderer>> updates = new ArrayList<>();
        try (MockWebServer server = new MockWebServer();
             DlnaRenderer.DescriptionResolver resolver = new DlnaRenderer.DescriptionResolver(updates::add)) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if ("/slow".equals(request.getPath())) {
                        slowRequested.countDown();
                        releaseSlow.await(5, TimeUnit.SECONDS);
                        return description("Slow");
                    }
                    return description("Fast");
                }
            });
            server.start();
            try {
                resolver.accept(candidate("slow", server.url("/slow").toString()));
                assertTrue(slowRequested.await(2, TimeUnit.SECONDS));
                resolver.accept(candidate("fast", server.url("/fast").toString()));
                resolver.accept(candidate("fast", server.url("/fast").toString()));
                awaitUpdate(resolver, updates);
                assertEquals(1, updates.size());
                assertEquals(1, updates.get(0).size());
                assertEquals("Fast", updates.get(0).get(0).name);
                // No finish() call yet: this is an incremental, usable snapshot.
                assertNotNull(updates.get(0).get(0).controlUrl);
                assertEquals(2, server.getRequestCount());
            } finally { releaseSlow.countDown(); }
            List<DlnaRenderer> result = resolver.finish();
            assertEquals(2, result.size());
            assertEquals("Fast", result.get(0).name);
            assertEquals(2, updates.size());
            assertEquals(1, updates.get(0).size()); // earlier snapshots are not mutated
            assertEquals(2, updates.get(1).size());
        }
    }

    @Test public void failedDescriptionRemainsDiagnosticOnly() throws Exception {
        List<List<DlnaRenderer>> updates = new ArrayList<>();
        try (MockWebServer server = new MockWebServer();
             DlnaRenderer.DescriptionResolver resolver = new DlnaRenderer.DescriptionResolver(updates::add)) {
            for (int i = 0; i < 3; i++) server.enqueue(new MockResponse().setResponseCode(204));
            server.start();
            resolver.accept(candidate("invalid", server.url("/invalid").toString()));
            List<DlnaRenderer> diagnostic = resolver.finish();
            assertEquals(3, server.getRequestCount());
            assertEquals(1, diagnostic.size());
            assertFalse(diagnostic.get(0).descriptionComplete);
            assertTrue(updates.isEmpty());
        }
    }

    @Test public void transientDescriptionFailureCanStillPublishUsableDevice() throws Exception {
        List<List<DlnaRenderer>> updates = new ArrayList<>();
        try (MockWebServer server = new MockWebServer();
             DlnaRenderer.DescriptionResolver resolver = new DlnaRenderer.DescriptionResolver(updates::add)) {
            server.enqueue(new MockResponse().setResponseCode(204));
            server.enqueue(description("Recovered"));
            server.start();
            resolver.accept(candidate("retry", server.url("/retry").toString()));
            awaitUpdate(resolver, updates);
            assertEquals("Recovered", updates.get(0).get(0).name);
            assertEquals(1, resolver.finish().size());
            assertEquals(2, server.getRequestCount());
        }
    }

    @Test public void staleDescriptionCannotReplaceNewLocationForSameDevice() throws Exception {
        CountDownLatch oldRequested = new CountDownLatch(1);
        CountDownLatch releaseOld = new CountDownLatch(1);
        List<List<DlnaRenderer>> updates = new ArrayList<>();
        try (MockWebServer server = new MockWebServer();
             DlnaRenderer.DescriptionResolver resolver = new DlnaRenderer.DescriptionResolver(updates::add)) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if ("/old".equals(request.getPath())) {
                        oldRequested.countDown();
                        releaseOld.await(5, TimeUnit.SECONDS);
                        return description("Old");
                    }
                    return description("New");
                }
            });
            server.start();
            try {
                resolver.accept(candidate("same-uuid", server.url("/old").toString()));
                assertTrue(oldRequested.await(2, TimeUnit.SECONDS));
                resolver.accept(candidate("same-uuid", server.url("/new").toString()));
                awaitUpdate(resolver, updates);
                assertEquals("New", updates.get(0).get(0).name);
            } finally { releaseOld.countDown(); }
            List<DlnaRenderer> result = resolver.finish();
            assertEquals(1, result.size());
            assertEquals("New", result.get(0).name);
            assertEquals(1, updates.size());
        }
    }

    private static void awaitUpdate(DlnaRenderer.DescriptionResolver resolver,
                                    List<List<DlnaRenderer>> updates) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (updates.isEmpty() && System.nanoTime() < deadline) {
            resolver.drain();
            if (updates.isEmpty()) Thread.sleep(10);
        }
        assertFalse("Usable device was not published while discovery was still active", updates.isEmpty());
    }

    private static DlnaRenderer.DiscoveryCandidate candidate(String uuid, String location) {
        return new DlnaRenderer.DiscoveryCandidate(location, "uuid:" + uuid,
                "urn:schemas-upnp-org:service:AVTransport:1", null, null, null, "127.0.0.1");
    }

    private static MockResponse description(String name) {
        return new MockResponse().setHeader("Content-Type", "text/xml").setBody(
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><friendlyName>" + name
                + "</friendlyName><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1"
                + "</serviceType><controlURL>/control</controlURL></service></serviceList></device></root>");
    }
}
