package de.danoeh.antennapod.net.download.service.feed.remote;

import org.junit.Test;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HttpDownloaderTest {
    @Test
    public void testParseRetryAfterSeconds() {
        assertEquals(-1, HttpDownloader.parseRetryAfterSeconds(null));
        assertEquals(-1, HttpDownloader.parseRetryAfterSeconds(""));
        assertEquals(-1, HttpDownloader.parseRetryAfterSeconds("invalid"));
        assertEquals(-1, HttpDownloader.parseRetryAfterSeconds("-5"));
        assertEquals(1, HttpDownloader.parseRetryAfterSeconds("0"));
        assertEquals(120, HttpDownloader.parseRetryAfterSeconds("120"));
        assertEquals(120, HttpDownloader.parseRetryAfterSeconds(" 120 "));
        assertEquals(3600, HttpDownloader.parseRetryAfterSeconds("99999"));
    }

    @Test
    public void testParseRetryAfterHttpDate() {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));

        String future = format.format(new Date(System.currentTimeMillis() + 180_000L));
        long parsed = HttpDownloader.parseRetryAfterSeconds(future);
        assertTrue("Expected ~180s, got " + parsed, parsed >= 170 && parsed <= 185);

        String past = format.format(new Date(System.currentTimeMillis() - 60_000L));
        assertEquals(1, HttpDownloader.parseRetryAfterSeconds(past));

        String farFuture = format.format(new Date(System.currentTimeMillis() + 10_000_000L));
        assertEquals(3600, HttpDownloader.parseRetryAfterSeconds(farFuture));
    }
}
