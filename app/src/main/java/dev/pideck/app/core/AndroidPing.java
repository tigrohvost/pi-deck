package dev.pideck.app.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A single, bounded ICMP measurement on PI//DECK's normal Android network. */
public final class AndroidPing {
    private static final Pattern DOMAIN = Pattern.compile(
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");
    private static final Pattern OCTET = Pattern.compile("0|[1-9][0-9]{0,2}");
    private static final Pattern COUNTS = Pattern.compile(
            "(?m)^4 packets transmitted, ([0-4]) (?:packets )?received, "
                    + "(?:\\+[0-9]+ (?:errors|duplicates), )*"
                    + "(0|25|50|75|100)(?:\\.0+)?% packet loss(?:, time [0-9]+ms)?$");
    private static final String MILLIS = "([0-9]{1,5}(?:\\.[0-9]{1,6})?)";
    private static final Pattern RTT = Pattern.compile(
            "(?m)^(?:rtt|round-trip) min/avg/max(?:/mdev|/stddev)? = "
                    + MILLIS + "/" + MILLIS + "/" + MILLIS + "(?:/" + MILLIS + ")? ms(?:, .*)?$");

    private AndroidPing() {}

    public static boolean validHost(String host) {
        if (host == null || host.length() > 253) return false;
        if (DOMAIN.matcher(host).matches()) return true;
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) return false;
        for (String octet : octets) {
            if (!OCTET.matcher(octet).matches() || Integer.parseInt(octet) > 255) return false;
        }
        return true;
    }

    /** Run on the worker thread. The target is a single argument, never shell text. */
    public static String run(String host, UiLanguage lang) {
        if (!validHost(host)) return lang.pick("Некорректный адрес для пинга.", "Invalid ping target.");
        String target = target(host, lang);
        Process process = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            ProcessBuilder builder = new ProcessBuilder("/system/bin/ping", "-n", "-c", "4", "-W", "2", host);
            builder.environment().put("LC_ALL", "C");
            process = builder.redirectErrorStream(true).start();
            // Four numeric replies fit in the pipe. Bound the entire command, including DNS.
            try (InputStream output = process.getInputStream()) {
                if (!process.waitFor(9, TimeUnit.SECONDS)) {
                    return target + lang.pick("Превышено время ожидания.", "The ping timed out.");
                }
                byte[] bytes = new byte[4096];
                int size = 0;
                while (size < bytes.length) {
                    int n = output.read(bytes, size, bytes.length - size);
                    if (n == -1) break;
                    size += n;
                }
                return summarize(host, size == bytes.length ? "" : new String(bytes, 0, size,
                        StandardCharsets.UTF_8), process.exitValue(), lang);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return target + lang.pick("Проверка отменена.", "Ping cancelled.");
        } catch (IOException | SecurityException e) {
            return target + lang.pick("Не удалось выполнить системный ping.", "Could not run system ping.");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private static String target(String host, UiLanguage lang) {
        return lang.pick("Пинг из PI//DECK до ", "Ping from PI//DECK to ") + host + ". ";
    }

    static String summarize(String host, String output, int code, UiLanguage lang) {
        String target = target(host, lang);
        String failure = target + lang.pick(
                "Нет достоверной статистики пинга.", "No reliable ping statistics.");
        Matcher counts = COUNTS.matcher(output);
        if (!counts.find()) {
            String error = output.toLowerCase(Locale.ROOT);
            if (error.contains("unknown host") || error.contains("bad address")
                    || error.contains("name or service not known") || error.contains("name resolution")
                    || error.contains("no address associated")) {
                return target + lang.pick("Не удалось определить IP-адрес по DNS.", "DNS lookup failed.");
            }
            if (error.contains("unreachable")) {
                return target + lang.pick("Сеть или узел недоступны.", "Network or host unreachable.");
            }
            return failure;
        }
        int received = Integer.parseInt(counts.group(1));
        int loss = Integer.parseInt(counts.group(2));
        if (counts.find() || loss != 100 - 25 * received) return failure;
        String totals = lang.pick("Ответов ", "Replies ") + received + "/4"
                + lang.pick(", потери ", ", packet loss ") + loss + "%. ";
        // "time 3066ms" is the duration of the command, even if every packet was lost.
        if (received == 0) {
            return target + totals + lang.pick(
                    "Задержку измерить не удалось. Сеть или VPN могут фильтровать ICMP.",
                    "Latency unavailable. The network or VPN may filter ICMP.");
        }
        Matcher rtt = RTT.matcher(output);
        if (code != 0 || !rtt.find()) return failure;
        String min = rtt.group(1), avg = rtt.group(2), max = rtt.group(3);
        if (rtt.find() || Double.parseDouble(min) > Double.parseDouble(avg)
                || Double.parseDouble(avg) > Double.parseDouble(max)) return failure;
        return target + totals + lang.pick("RTT (мин/сред/макс) ", "RTT (min/avg/max) ")
                + min + "/" + avg + "/" + max + lang.pick(" мс.", " ms.");
    }
}
