package dev.pideck.app.core;

import static dev.pideck.app.core.UiLanguage.ENGLISH;
import static dev.pideck.app.core.UiLanguage.RUSSIAN;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AndroidPingTest {
    private static final String HOST = "yandex.ru";
    private static final String FULL =
            "4 packets transmitted, 4 received, 0% packet loss, time 3005ms\n"
                    + "rtt min/avg/max/mdev = 11.528/13.371/15.753/1.768 ms\n";

    @Test
    public void acceptsOnlyOneCanonicalTarget() {
        for (String host : new String[]{HOST, "a.b-c.example", "1.2.3.4", "255.0.0.1",
                "a".repeat(63) + ".net", "x.".repeat(125) + "net"}) {
            assertTrue(host, AndroidPing.validHost(host));
        }
        for (String host : new String[]{null, "", "localhost", ".com", "a..org", "a-.org", "x.y",
                "a.b2", "a.ru.", "Яндекс.рф", "UPPER.com", "1.2.3", "1.2.3.256", "01.2.3.4", "::1",
                "-i.ru", "a.ru b.ru", "a.ru\n", "a.ru;id", "$(id).ru", "https://a.ru", "a.ru:80",
                "a".repeat(64) + ".org", "x.".repeat(125) + "info"}) {
            assertFalse(host, AndroidPing.validHost(host));
        }
        assertEquals("Invalid ping target.", AndroidPing.run("-c 999 yandex.ru", ENGLISH));
    }

    @Test
    public void totalLossHasNoLatencyEvenWhenTheCommandRanForThreeSeconds() {
        String output = "PING yandex.ru (77.88.55.88) 56(84) bytes of data.\n\n"
                + "--- yandex.ru ping statistics ---\n"
                + "4 packets transmitted, 0 received, 100% packet loss, time 3066ms\n";
        String answer = AndroidPing.summarize(HOST, output, 1, RUSSIAN);
        assertTrue(answer.contains("Ответов 0/4, потери 100%"));
        assertTrue(answer.contains("VPN"));
        assertFalse(answer.contains("3066"));
        assertFalse(answer.contains(" мс"));
    }

    @Test
    public void fullAndPartialRepliesReportMeasuredRoundTrips() {
        String answer = AndroidPing.summarize(HOST, FULL, 0, RUSSIAN);
        assertTrue(answer.contains("PI//DECK до yandex.ru"));
        assertTrue(answer.contains("Ответов 4/4, потери 0%"));
        assertTrue(answer.contains("11.528/13.371/15.753 мс"));
        assertFalse(answer.contains("3005"));
        String partial = FULL.replace("4 received, 0%", "3 received, +1 errors, 25%");
        String english = AndroidPing.summarize(HOST, partial, 0, ENGLISH);
        assertTrue(english.contains("Replies 3/4, packet loss 25%"));
        assertTrue(english.contains("11.528/13.371/15.753 ms"));
    }

    @Test
    public void reportsDnsFailureAndRejectsUnreliableStatistics() {
        assertTrue(AndroidPing.summarize(HOST, "ping: unknown host yandex.ru\n", 2, RUSSIAN)
                .contains("DNS"));
        for (String output : new String[]{"", "time=4 ms", FULL + FULL, FULL.split("\n")[0],
                FULL.replace("4 received", "2 received"), FULL.replace("11.528", "18.004"),
                FULL.replace("13.371", "NaN")}) {
            assertTrue(AndroidPing.summarize(HOST, output, 0, ENGLISH)
                    .endsWith("No reliable ping statistics."));
        }
        assertTrue(AndroidPing.summarize(HOST, FULL, 2, ENGLISH)
                .endsWith("No reliable ping statistics."));
    }
}
