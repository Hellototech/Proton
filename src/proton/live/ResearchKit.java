package proton.live;

import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import proton.automation.CdpBrowserKit;
import proton.core.AppState;
import proton.core.NetKit;

/**
 * Clean web research utility for PROTON Live.
 * Queries DuckDuckGo HTML/Lite via NetKit (with optional CdpBrowserKit fallback),
 * fetches top sources, strips boilerplate HTML/cookie banners, and returns
 * structured Markdown notes ready for the Research drawer and voice readout.
 */
public final class ResearchKit {

    private static final int MAX_RESULTS = 3;
    private static final int SEARCH_CONNECT_TIMEOUT_MS = 5_000;
    private static final int SEARCH_READ_TIMEOUT_MS = 8_000;
    private static final int PAGE_CONNECT_TIMEOUT_MS = 4_500;
    private static final int PAGE_READ_TIMEOUT_MS = 7_000;
    private static final int MAX_NOTES_PER_SOURCE = 1_050;
    private static final int MAX_KEY_TAKEAWAYS = 5;
    private static final int MAX_HTML_INPUT_CHARS = 400_000;
    private static final int DEFAULT_VOICE_SUMMARY_CHARS = 420;

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern TITLE_RX =
            Pattern.compile("(?is)<title[^>]*>(.*?)</title>");
    private static final Pattern DDG_HTML_LINK_RX =
            Pattern.compile("(?is)<a[^>]*class\\s*=\\s*[\"'][^\"']*result__a[^\"']*[\"'][^>]*href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>");
    private static final Pattern DDG_HTML_SNIPPET_RX =
            Pattern.compile("(?is)class\\s*=\\s*[\"'][^\"']*result__snippet[^\"']*[\"'][^>]*>(.*?)</(?:a|div|span)>");
    private static final Pattern DDG_LITE_LINK_RX =
            Pattern.compile("(?is)<a[^>]*href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*class\\s*=\\s*[\"'][^\"']*result-link[^\"']*[\"'][^>]*>(.*?)</a>"
                    + "|<a[^>]*class\\s*=\\s*[\"'][^\"']*result-link[^\"']*[\"'][^>]*href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>");
    private static final Pattern DDG_LITE_SNIPPET_RX =
            Pattern.compile("(?is)<td[^>]*class\\s*=\\s*[\"'][^\"']*result-snippet[^\"']*[\"'][^>]*>(.*?)</td>");
    private static final Pattern GENERIC_LINK_RX =
            Pattern.compile("(?is)<a[^>]*href\\s*=\\s*[\"'](https?://[^\"'\\s<>]+|//duckduckgo\\.com/l/\\?[^\"'\\s<>]+)[\"'][^>]*>(.*?)</a>");

    private static final Pattern COMMENT_RX = Pattern.compile("(?is)<!--.*?-->");
    private static final Pattern HEAD_RX = Pattern.compile("(?is)<head\\b[^>]*>.*?</head>");
    private static final Pattern STRIP_BLOCKS_RX = Pattern.compile(
            "(?is)<(script|style|noscript|svg|template|nav|footer|aside|form|iframe|canvas|button)\\b[^>]*>.*?</\\1\\s*>");
    private static final Pattern COOKIE_ATTR_RX = Pattern.compile(
            "(?i)\\b(?:cookie[-_]?(?:banner|consent|notice|popup|bar|modal|wall|policy|pref|prefs|preferences|settings?|box|dialog|overlay|wrapper|message|alert|card)|consent[-_]?(?:banner|modal|popup|dialog|overlay|bar|wall|manager|wrapper)|gdpr|onetrust|cookiebot|cmp-banner|privacy-banner|cc-window|sp_message|didomi|trustarc|qc-cmp)\\b");
    private static final Pattern HEADING_RX = Pattern.compile("(?is)<h([1-6])\\b[^>]*>(.*?)</h\\1\\s*>");
    private static final Pattern LIST_ITEM_RX = Pattern.compile("(?is)<li\\b[^>]*>(.*?)</li>");
    private static final Pattern BLOCK_BREAK_RX = Pattern.compile(
            "(?is)</?(?:p|div|section|article|main|tr|blockquote|pre|ul|ol|dl|dt|dd|hr|br)\\b[^>]*>");
    private static final Pattern ANY_TAG_RX = Pattern.compile("(?is)<[^>]+>");
    private static final Pattern NUMERIC_ENTITY_RX = Pattern.compile("&#(x?[0-9a-fA-F]+);");

    private static final Pattern NOISE_LINE_RX = Pattern.compile(
            "(?i)^(?:accept(?: all)? cookies?|manage cookies?|cookie (?:policy|settings|preferences)|"
            + "privacy policy|terms of (?:service|use)|skip to (?:main )?content|"
            + "sign in|log in|sign up|subscribe(?: now)?|advertisement|sponsored|"
            + "enable javascript|javascript is required|checking your browser|"
            + "all rights reserved|menu|search|close|back to top)$");

    private static final class SearchResultBatch {
        final List<SearchHit> hits;
        final boolean challengeSeen;

        SearchResultBatch(List<SearchHit> hits, boolean challengeSeen) {
            this.hits = hits;
            this.challengeSeen = challengeSeen;
        }
    }

    private static final class SearchHit {
        final String title;
        final String url;
        final String snippet;

        SearchHit(String title, String url, String snippet) {
            this.title = title;
            this.url = url;
            this.snippet = snippet;
        }
    }

    private static final class PageNote {
        final String title;
        final String url;
        final String markdownNotes;
        final List<String> bulletCandidates;

        PageNote(String title, String url, String markdownNotes, List<String> bulletCandidates) {
            this.title = title;
            this.url = url;
            this.markdownNotes = markdownNotes;
            this.bulletCandidates = bulletCandidates;
        }
    }

    private ResearchKit() {}

    public static String researchTopic(String query) {
        return researchTopic(query, null);
    }

    /**
     * Researches a topic on the web and returns structured Markdown notes.
     * Never throws uncaught exceptions; reports progress through onProgress when provided.
     */
    public static String researchTopic(String query, Consumer<String> onProgress) {
        String cleanQuery = query == null ? "" : query.replaceAll("\\s+", " ").trim();
        if (cleanQuery.isEmpty()) {
            return "# Research\n\nNo query provided.";
        }

        final long epoch = AppState.currentEpoch();
        final BooleanSupplier abortCheck = () ->
                Thread.currentThread().isInterrupted() || !AppState.isEpochCurrent(epoch);

        try {
            emit(onProgress, "Searching web for: " + cleanQuery);
            List<SearchHit> hits = searchWeb(cleanQuery, abortCheck, onProgress);

            if (abortCheck.getAsBoolean()) {
                return "# Research: " + cleanQuery + "\n\nResearch cancelled.";
            }

            if (hits.isEmpty()) {
                emit(onProgress, "No live search results available.");
                return "# Research: " + cleanQuery + "\n\n"
                        + "No live web results were retrieved (network offline, search rate-limited, or no matching pages found).";
            }

            List<SearchHit> topHits = hits.subList(0, Math.min(MAX_RESULTS, hits.size()));
            emit(onProgress, "Fetching top " + topHits.size() + " source" + (topHits.size() == 1 ? "" : "s") + "...");

            List<PageNote> notes = fetchPagesConcurrently(topHits, abortCheck, onProgress);
            emit(onProgress, "Distilling clean Markdown notes...");
            String markdown = formatMarkdownSummary(cleanQuery, notes);
            emit(onProgress, "Research complete (" + notes.size() + " source" + (notes.size() == 1 ? "" : "s") + ").");
            return markdown;
        } catch (Throwable ex) {
            emit(onProgress, "Research interrupted: " + safeMsg(ex));
            return "# Research: " + cleanQuery + "\n\nUnable to complete web research: " + safeMsg(ex);
        }
    }

    /**
     * Produces a concise plain-text readout suitable for Live voice output
     * from structured Markdown notes produced by {@link #researchTopic(String, Consumer)}.
     */
    public static String toVoiceSummary(String markdownNotes) {
        return toVoiceSummary(markdownNotes, DEFAULT_VOICE_SUMMARY_CHARS);
    }

    public static String toVoiceSummary(String markdownNotes, int maxChars) {
        if (markdownNotes == null || markdownNotes.isBlank()) {
            return "No research notes available.";
        }
        int limit = Math.max(80, maxChars);
        StringBuilder sb = new StringBuilder();
        String[] lines = markdownNotes.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        boolean inTakeaways = false;
        int added = 0;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("## ")) {
                inTakeaways = line.toLowerCase(Locale.ROOT).contains("key takeaways");
                continue;
            }
            if (line.startsWith("#") || line.startsWith("Source:")) continue;
            if (inTakeaways && line.startsWith("- ")) {
                String point = line.substring(2).trim();
                if (point.isEmpty()) continue;
                if (sb.length() > 0) sb.append(' ');
                sb.append(point);
                if (!point.endsWith(".") && !point.endsWith("!") && !point.endsWith("?")) {
                    sb.append('.');
                }
                added++;
                if (added >= 3 || sb.length() >= limit) break;
            }
        }
        if (sb.length() == 0) {
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("Source:")) continue;
                if (line.startsWith("- ")) line = line.substring(2).trim();
                if (line.length() < 15) continue;
                if (sb.length() > 0) sb.append(' ');
                sb.append(line);
                if (sb.length() >= limit) break;
            }
        }
        String out = sb.toString().replaceAll("\\s+", " ").trim();
        if (out.isEmpty()) return "Research complete. Open the Research drawer for details.";
        if (out.length() > limit) {
            int cut = out.lastIndexOf(". ", limit);
            if (cut < limit / 2) cut = out.lastIndexOf(' ', limit);
            if (cut < limit / 2) cut = limit;
            out = out.substring(0, cut).trim();
            if (!out.endsWith(".")) out += "...";
        }
        return out;
    }

    /* =====================================================================
     *  SEARCH PROVIDERS (NetKit primary + CdpBrowserKit fallback)
     * ===================================================================== */

    private static List<SearchHit> searchWeb(String query, BooleanSupplier abortCheck, Consumer<String> onProgress) {
        String encoded = AppState.enc(query);
        boolean challengeSeen = false;

        // 1. DuckDuckGo HTML endpoint
        SearchResultBatch htmlBatch = queryDdgHtml("https://html.duckduckgo.com/html/?q=" + encoded, abortCheck);
        if (!htmlBatch.hits.isEmpty()) return htmlBatch.hits;
        challengeSeen |= htmlBatch.challengeSeen;

        if (abortCheck.getAsBoolean()) return Collections.emptyList();

        // 2. DuckDuckGo Lite endpoint
        emit(onProgress, "Trying DuckDuckGo Lite search...");
        SearchResultBatch liteBatch = queryDdgLite("https://lite.duckduckgo.com/lite/?q=" + encoded, abortCheck);
        if (!liteBatch.hits.isEmpty()) return liteBatch.hits;
        challengeSeen |= liteBatch.challengeSeen;

        if (abortCheck.getAsBoolean()) return Collections.emptyList();

        // 3. CdpBrowserKit fallback only if enabled & available and no anti-bot challenge was encountered.
        if (CdpBrowserKit.enabled && !challengeSeen) {
            emit(onProgress, "Falling back to browser search...");
            List<SearchHit> cdpHits = queryViaCdp("https://html.duckduckgo.com/html/?q=" + encoded, abortCheck);
            if (!cdpHits.isEmpty()) return cdpHits;
        }

        // 4. Last-resort DuckDuckGo Instant Answer JSON API
        return queryDdgInstantApi(query, abortCheck);
    }

    private static SearchResultBatch queryDdgHtml(String url, BooleanSupplier abortCheck) {
        try {
            NetKit.HttpRes res = NetKit.get(url, browserHeaders("https://html.duckduckgo.com/"),
                    SEARCH_CONNECT_TIMEOUT_MS, SEARCH_READ_TIMEOUT_MS, true, false, abortCheck);
            if (res.statusCode < 200 || res.statusCode >= 300 || res.body.isBlank()) {
                return new SearchResultBatch(Collections.emptyList(), false);
            }
            String body = capHtml(res.body);
            if (looksLikeChallengePage(body)) {
                return new SearchResultBatch(Collections.emptyList(), true);
            }
            return new SearchResultBatch(parseDdgHtmlResults(body), false);
        } catch (Throwable ignored) {
            return new SearchResultBatch(Collections.emptyList(), false);
        }
    }

    private static SearchResultBatch queryDdgLite(String url, BooleanSupplier abortCheck) {
        try {
            NetKit.HttpRes res = NetKit.get(url, browserHeaders("https://lite.duckduckgo.com/"),
                    SEARCH_CONNECT_TIMEOUT_MS, SEARCH_READ_TIMEOUT_MS, true, false, abortCheck);
            if (res.statusCode < 200 || res.statusCode >= 300 || res.body.isBlank()) {
                return new SearchResultBatch(Collections.emptyList(), false);
            }
            String body = capHtml(res.body);
            if (looksLikeChallengePage(body)) {
                return new SearchResultBatch(Collections.emptyList(), true);
            }
            return new SearchResultBatch(parseDdgLiteResults(body), false);
        } catch (Throwable ignored) {
            return new SearchResultBatch(Collections.emptyList(), false);
        }
    }

    private static List<SearchHit> queryViaCdp(String url, BooleanSupplier abortCheck) {
        if (abortCheck.getAsBoolean()) return Collections.emptyList();
        try {
            if (!CdpBrowserKit.ensureConnected(null)) {
                return Collections.emptyList();
            }
            CdpBrowserKit.navigate(url);
            if (abortCheck.getAsBoolean()) return Collections.emptyList();
            String html = CdpBrowserKit.evalJson("document.documentElement ? document.documentElement.outerHTML : ''", 4000);
            if (html == null || html.isBlank() || "null".equals(html)) return Collections.emptyList();
            String capped = capHtml(html);
            if (looksLikeChallengePage(capped)) return Collections.emptyList();
            List<SearchHit> parsed = parseDdgHtmlResults(capped);
            if (parsed.isEmpty()) parsed = parseDdgLiteResults(capped);
            if (parsed.isEmpty()) parsed = parseGenericLinks(capped);
            return parsed;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static List<SearchHit> queryDdgInstantApi(String query, BooleanSupplier abortCheck) {
        try {
            String apiUrl = "https://api.duckduckgo.com/?q=" + AppState.enc(query)
                    + "&format=json&no_html=1&skip_disambig=1";
            NetKit.HttpRes res = NetKit.get(apiUrl, browserHeaders(null),
                    SEARCH_CONNECT_TIMEOUT_MS, SEARCH_READ_TIMEOUT_MS, true, false, abortCheck);
            if (res.statusCode < 200 || res.statusCode >= 300 || res.body.isBlank()) {
                return Collections.emptyList();
            }
            Object root = WorkflowVault.tryParseJson(res.body);
            if (!(root instanceof Map<?, ?> map)) return Collections.emptyList();

            List<SearchHit> out = new ArrayList<>();
            Set<String> seenUrls = new LinkedHashSet<>();
            String abstractUrl = str(map.get("AbstractURL"));
            String abstractText = str(map.get("AbstractText"));
            String heading = str(map.get("Heading"));
            if (isValidResearchUrl(abstractUrl) && !abstractText.isEmpty() && seenUrls.add(abstractUrl)) {
                out.add(new SearchHit(heading.isEmpty() ? domainOf(abstractUrl) : heading, abstractUrl, abstractText));
            }
            Object related = map.get("RelatedTopics");
            if (related instanceof List<?> list) {
                collectRelatedTopics(list, out, seenUrls);
            }
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static void collectRelatedTopics(List<?> list, List<SearchHit> out, Set<String> seenUrls) {
        for (Object item : list) {
            if (out.size() >= MAX_RESULTS) return;
            if (!(item instanceof Map<?, ?> rm)) continue;
            Object nested = rm.get("Topics");
            if (nested instanceof List<?> nestedList) {
                collectRelatedTopics(nestedList, out, seenUrls);
                continue;
            }
            String u = str(rm.get("FirstURL"));
            String txt = str(rm.get("Text"));
            if (isValidResearchUrl(u) && !txt.isEmpty() && seenUrls.add(u)) {
                out.add(new SearchHit(domainOf(u), u, txt));
            }
        }
    }

    static List<SearchHit> parseDdgHtmlResults(String html) {
        if (html == null || html.isEmpty()) return Collections.emptyList();
        String safe = capHtml(html);
        List<int[]> linkSpans = new ArrayList<>();
        List<String> rawHrefs = new ArrayList<>();
        List<String> rawTitles = new ArrayList<>();
        Matcher lm = DDG_HTML_LINK_RX.matcher(safe);
        while (lm.find()) {
            linkSpans.add(new int[]{lm.start(), lm.end()});
            rawHrefs.add(lm.group(1));
            rawTitles.add(lm.group(2));
            if (linkSpans.size() >= 12) break;
        }
        List<SearchHit> hits = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        for (int i = 0; i < linkSpans.size(); i++) {
            String resolved = unwrapRedirectUrl(decodeHtmlEntities(rawHrefs.get(i)));
            if (!isValidResearchUrl(resolved) || !seenUrls.add(resolved)) continue;
            String title = cleanInlineText(rawTitles.get(i));
            int regionStart = linkSpans.get(i)[1];
            int regionEnd = (i + 1 < linkSpans.size()) ? linkSpans.get(i + 1)[0] : Math.min(safe.length(), regionStart + 2000);
            String snippet = extractFirstMatch(DDG_HTML_SNIPPET_RX, safe, regionStart, regionEnd);
            hits.add(new SearchHit(title.isEmpty() ? domainOf(resolved) : title, resolved, snippet));
            if (hits.size() >= 6) break;
        }
        return hits;
    }

    static List<SearchHit> parseDdgLiteResults(String html) {
        if (html == null || html.isEmpty()) return Collections.emptyList();
        String safe = capHtml(html);
        List<int[]> linkSpans = new ArrayList<>();
        List<String> rawHrefs = new ArrayList<>();
        List<String> rawTitles = new ArrayList<>();
        Matcher lm = DDG_LITE_LINK_RX.matcher(safe);
        while (lm.find()) {
            linkSpans.add(new int[]{lm.start(), lm.end()});
            rawHrefs.add(lm.group(1) != null ? lm.group(1) : lm.group(3));
            rawTitles.add(lm.group(2) != null ? lm.group(2) : lm.group(4));
            if (linkSpans.size() >= 12) break;
        }
        List<SearchHit> hits = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        for (int i = 0; i < linkSpans.size(); i++) {
            String resolved = unwrapRedirectUrl(decodeHtmlEntities(rawHrefs.get(i)));
            if (!isValidResearchUrl(resolved) || !seenUrls.add(resolved)) continue;
            String title = cleanInlineText(rawTitles.get(i));
            int regionStart = linkSpans.get(i)[1];
            int regionEnd = (i + 1 < linkSpans.size()) ? linkSpans.get(i + 1)[0] : Math.min(safe.length(), regionStart + 2000);
            String snippet = extractFirstMatch(DDG_LITE_SNIPPET_RX, safe, regionStart, regionEnd);
            hits.add(new SearchHit(title.isEmpty() ? domainOf(resolved) : title, resolved, snippet));
            if (hits.size() >= 6) break;
        }
        return hits;
    }

    private static String extractFirstMatch(Pattern rx, String text, int start, int end) {
        if (start >= end || start < 0) return "";
        int clampedEnd = Math.min(text.length(), Math.min(end, start + 2500));
        Matcher m = rx.matcher(text.substring(start, clampedEnd));
        return m.find() ? cleanInlineText(m.group(1)) : "";
    }

    private static List<SearchHit> parseGenericLinks(String html) {
        List<SearchHit> hits = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        Matcher m = GENERIC_LINK_RX.matcher(html);
        while (m.find()) {
            String resolved = unwrapRedirectUrl(decodeHtmlEntities(m.group(1)));
            String title = cleanInlineText(m.group(2));
            if (title.length() < 4) continue;
            if (isValidResearchUrl(resolved) && seenUrls.add(resolved)) {
                hits.add(new SearchHit(title, resolved, ""));
                if (hits.size() >= 6) break;
            }
        }
        return hits;
    }

    /* =====================================================================
     *  CONCURRENT SOURCE FETCH & EXTRACTION
     * ===================================================================== */

    private static List<PageNote> fetchPagesConcurrently(
            List<SearchHit> hits,
            BooleanSupplier abortCheck,
            Consumer<String> onProgress) {
        int poolSize = Math.min(MAX_RESULTS, hits.size());
        ExecutorService pool = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "proton-research-fetch");
            t.setDaemon(true);
            return t;
        });

        try {
            List<Callable<PageNote>> tasks = new ArrayList<>(hits.size());
            for (int i = 0; i < hits.size(); i++) {
                final int index = i + 1;
                final int total = hits.size();
                final SearchHit hit = hits.get(i);
                tasks.add(() -> {
                    if (abortCheck.getAsBoolean()) {
                        return fallbackNoteFromSnippet(hit);
                    }
                    emit(onProgress, "Reading source " + index + "/" + total + ": " + domainOf(hit.url));
                    return fetchAndExtractPage(hit, abortCheck);
                });
            }

            List<Future<PageNote>> futures = pool.invokeAll(tasks, 14, TimeUnit.SECONDS);
            List<PageNote> notes = new ArrayList<>(hits.size());
            for (int i = 0; i < hits.size(); i++) {
                Future<PageNote> f = futures.get(i);
                try {
                    if (f.isDone() && !f.isCancelled()) {
                        PageNote note = f.get();
                        if (note != null) {
                            notes.add(note);
                            continue;
                        }
                    }
                } catch (Throwable ignored) {}
                notes.add(fallbackNoteFromSnippet(hits.get(i)));
            }
            return notes;
        } catch (Throwable ignored) {
            List<PageNote> fallback = new ArrayList<>(hits.size());
            for (SearchHit hit : hits) fallback.add(fallbackNoteFromSnippet(hit));
            return fallback;
        } finally {
            pool.shutdownNow();
        }
    }

    private static PageNote fetchAndExtractPage(SearchHit hit, BooleanSupplier abortCheck) {
        String html = "";
        try {
            NetKit.HttpRes res = NetKit.get(hit.url, browserHeaders(hit.url),
                    PAGE_CONNECT_TIMEOUT_MS, PAGE_READ_TIMEOUT_MS, true, false, abortCheck);
            if (res.statusCode >= 200 && res.statusCode < 300 && !res.body.isBlank()) {
                html = capHtml(res.body);
            }
        } catch (Throwable ignored) {}

        if (looksLikeChallengePage(html)) {
            return fallbackNoteFromSnippet(hit, "page gated by verification check; full text not fetched");
        }

        String pageTitle = extractHtmlTitle(html);
        if (pageTitle.isEmpty()) pageTitle = hit.title;

        String md = html.isEmpty() ? "" : htmlToMarkdown(html, MAX_NOTES_PER_SOURCE);

        // Fallback to CdpBrowserKit only for empty/JS-rendered pages (never to bypass a challenge page).
        if (md.length() < 140 && CdpBrowserKit.hasAttachedSession() && !abortCheck.getAsBoolean()) {
            String cdpText = tryExtractViaCdp(hit.url, abortCheck);
            if (cdpText.length() > md.length()) {
                md = cdpText;
            }
        }

        if (md.isBlank()) {
            return fallbackNoteFromSnippet(hit);
        }

        List<String> candidates = extractTopSentences(md, 3);
        if (candidates.isEmpty() && !hit.snippet.isEmpty()) {
            candidates.add(hit.snippet);
        }
        return new PageNote(pageTitle, hit.url, md, candidates);
    }

    private static String tryExtractViaCdp(String url, BooleanSupplier abortCheck) {
        try {
            if (abortCheck.getAsBoolean() || !CdpBrowserKit.ensureConnected(null)) return "";
            CdpBrowserKit.navigate(url);
            if (abortCheck.getAsBoolean()) return "";
            String js = "(() => {"
                    + "const kill = document.querySelectorAll('script,style,noscript,nav,footer,aside,[id*=\"cookie-banner\"],[class*=\"cookie-banner\"],[id*=\"cookie-consent\"],[class*=\"cookie-consent\"],[id*=\"onetrust\"],[class*=\"onetrust\"],[id*=\"gdpr\"],[class*=\"gdpr\"]');"
                    + "kill.forEach(e => { try { e.remove(); } catch(_) {} });"
                    + "const txt = document.body ? (document.body.innerText || '') : '';"
                    + "return txt.replace(/\\n{3,}/g, '\\n\\n').trim().slice(0, 2200);"
                    + "})()";
            String text = CdpBrowserKit.evalJson(js, 3500);
            if (text == null || text.isBlank() || "null".equals(text)) return "";
            if (looksLikeChallengePage(text)) return "";
            return trimNotes(filterLinesToMarkdown(text), MAX_NOTES_PER_SOURCE);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static PageNote fallbackNoteFromSnippet(SearchHit hit) {
        return fallbackNoteFromSnippet(hit, "full page text unavailable");
    }

    private static PageNote fallbackNoteFromSnippet(SearchHit hit, String reason) {
        String note = hit.snippet.isEmpty()
                ? "Source reachable at " + hit.url + " (" + reason + ")."
                : hit.snippet;
        List<String> cands = hit.snippet.isEmpty() ? Collections.emptyList() : List.of(hit.snippet);
        return new PageNote(hit.title, hit.url, note, cands);
    }

    /* =====================================================================
     *  HTML TO CLEAN MARKDOWN CONVERSION
     * ===================================================================== */

    public static String htmlToMarkdown(String html, int maxChars) {
        if (html == null || html.isBlank()) return "";

        String work = COMMENT_RX.matcher(capHtml(html)).replaceAll(" ");
        work = HEAD_RX.matcher(work).replaceAll(" ");
        work = STRIP_BLOCKS_RX.matcher(work).replaceAll(" ");
        work = stripCookieBannerContainers(work);

        // Convert headings and list items before stripping generic tags.
        work = replaceHeadings(work);
        work = replaceListItems(work);
        work = BLOCK_BREAK_RX.matcher(work).replaceAll("\n");
        work = ANY_TAG_RX.matcher(work).replaceAll(" ");
        work = decodeHtmlEntities(work);

        String cleaned = filterLinesToMarkdown(work);
        return trimNotes(cleaned, Math.max(200, maxChars));
    }

    /**
     * Removes div/section/dialog containers whose id or class clearly identifies
     * cookie/GDPR/consent banners, tracking nested depth cleanly without regex backtracking.
     */
    private static String stripCookieBannerContainers(String html) {
        StringBuilder out = new StringBuilder(html.length());
        int len = html.length();
        int i = 0;
        while (i < len) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                out.append(html, i, len);
                break;
            }
            out.append(html, i, lt);
            int gt = html.indexOf('>', lt + 1);
            if (gt < 0) {
                out.append(html, lt, len);
                break;
            }
            String tag = html.substring(lt, gt + 1);
            String containerTag = matchBannerContainerTag(tag);
            if (containerTag != null && !tag.endsWith("/>")) {
                int endIdx = findMatchingCloseTag(html, gt + 1, containerTag);
                i = (endIdx > gt) ? endIdx : (gt + 1);
            } else {
                out.append(tag);
                i = gt + 1;
            }
        }
        return out.toString();
    }

    private static String matchBannerContainerTag(String openTag) {
        String low = openTag.toLowerCase(Locale.ROOT);
        String tagName = null;
        if (low.startsWith("<div")) tagName = "div";
        else if (low.startsWith("<section")) tagName = "section";
        else if (low.startsWith("<dialog")) tagName = "dialog";
        if (tagName == null) return null;
        if (low.length() > tagName.length() + 1) {
            char next = low.charAt(tagName.length() + 1);
            if (!Character.isWhitespace(next) && next != '>') return null;
        }
        if (COOKIE_ATTR_RX.matcher(low).find()) {
            return tagName;
        }
        return null;
    }

    private static int findMatchingCloseTag(String html, int fromIdx, String tagName) {
        String openPrefix = "<" + tagName;
        String closePrefix = "</" + tagName;
        String low = html.toLowerCase(Locale.ROOT);
        int depth = 1;
        int pos = fromIdx;
        int len = html.length();
        while (pos < len && depth > 0) {
            int nextOpen = low.indexOf(openPrefix, pos);
            int nextClose = low.indexOf(closePrefix, pos);
            if (nextClose < 0) return -1;
            if (nextOpen >= 0 && nextOpen < nextClose) {
                int after = nextOpen + openPrefix.length();
                if (after < len && (Character.isWhitespace(low.charAt(after)) || low.charAt(after) == '>')) {
                    depth++;
                }
                pos = after;
            } else {
                int gt = low.indexOf('>', nextClose + closePrefix.length());
                if (gt < 0) return -1;
                depth--;
                pos = gt + 1;
            }
        }
        return depth == 0 ? pos : -1;
    }

    private static String replaceHeadings(String html) {
        Matcher m = HEADING_RX.matcher(html);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String text = cleanInlineText(m.group(2));
            if (text.isEmpty()) {
                m.appendReplacement(sb, "\n");
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement("\n#### " + text + "\n"));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceListItems(String html) {
        Matcher m = LIST_ITEM_RX.matcher(html);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String text = cleanInlineText(m.group(1));
            if (text.isEmpty()) {
                m.appendReplacement(sb, "\n");
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement("\n- " + text + "\n"));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String filterLinesToMarkdown(String raw) {
        String[] lines = raw.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        StringBuilder out = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();
        for (String line : lines) {
            String trimmed = line.replaceAll("[ \\t\\u00A0]+", " ").trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.length() < 3 && !trimmed.startsWith("#")) continue;
            if (NOISE_LINE_RX.matcher(trimmed).matches()) continue;
            String dedupKey = trimmed.toLowerCase(Locale.ROOT);
            if (!seen.add(dedupKey)) continue;
            if (out.length() > 0) out.append('\n');
            out.append(trimmed);
        }
        return out.toString();
    }

    private static String trimNotes(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        int cut = text.lastIndexOf('\n', maxChars);
        if (cut < maxChars / 2) cut = text.lastIndexOf(". ", maxChars);
        if (cut < maxChars / 2) cut = maxChars;
        return text.substring(0, cut).trim() + "\n...";
    }

    /* =====================================================================
     *  MARKDOWN SYNTHESIS & FORMATTING
     * ===================================================================== */

    private static String formatMarkdownSummary(String query, List<PageNote> notes) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Research: ").append(query).append("\n\n");

        List<String> takeaways = new ArrayList<>();
        Set<String> seenBullets = new LinkedHashSet<>();
        for (PageNote note : notes) {
            for (String cand : note.bulletCandidates) {
                String clean = cand.replaceAll("^[-*#\\s]+", "").trim();
                if (clean.length() < 20) continue;
                String key = clean.toLowerCase(Locale.ROOT);
                if (seenBullets.add(key)) {
                    takeaways.add(clean);
                    if (takeaways.size() >= MAX_KEY_TAKEAWAYS) break;
                }
            }
            if (takeaways.size() >= MAX_KEY_TAKEAWAYS) break;
        }

        if (!takeaways.isEmpty()) {
            sb.append("## Key Takeaways\n");
            for (String bullet : takeaways) {
                sb.append("- ").append(bullet).append('\n');
            }
            sb.append('\n');
        }

        sb.append("## Sources & Notes\n");
        for (int i = 0; i < notes.size(); i++) {
            PageNote n = notes.get(i);
            sb.append("### ").append(i + 1).append(". ").append(n.title).append('\n');
            sb.append("Source: ").append(n.url).append('\n');
            sb.append(n.markdownNotes).append("\n\n");
        }
        return sb.toString().trim();
    }

    private static List<String> extractTopSentences(String markdown, int limit) {
        List<String> out = new ArrayList<>();
        for (String line : markdown.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("- ")) t = t.substring(2).trim();
            if (t.length() < 24) continue;
            if (t.length() > 220) {
                int dot = t.indexOf(". ", 60);
                t = (dot > 0 && dot < 220) ? t.substring(0, dot + 1) : (t.substring(0, 217).trim() + "...");
            }
            out.add(t);
            if (out.size() >= limit) break;
        }
        return out;
    }

    /* =====================================================================
     *  URL, ENTITY & HEADER UTILITIES
     * ===================================================================== */

    private static Map<String, String> browserHeaders(String referer) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", USER_AGENT);
        headers.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
        headers.put("Accept-Language", "en-US,en;q=0.9");
        if (referer != null && !referer.isBlank()) {
            headers.put("Referer", referer);
        }
        return headers;
    }

    private static String extractHtmlTitle(String html) {
        if (html == null || html.isBlank()) return "";
        Matcher m = TITLE_RX.matcher(html);
        if (m.find()) {
            return cleanInlineText(m.group(1));
        }
        return "";
    }

    private static String cleanInlineText(String fragment) {
        if (fragment == null || fragment.isEmpty()) return "";
        String noTags = ANY_TAG_RX.matcher(fragment).replaceAll(" ");
        return decodeHtmlEntities(noTags).replaceAll("\\s+", " ").trim();
    }

    private static String decodeHtmlEntities(String text) {
        if (text == null || text.isEmpty()) return "";
        String s = text
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&hellip;", "...")
                .replace("&lsquo;", "'")
                .replace("&rsquo;", "'")
                .replace("&ldquo;", "\"")
                .replace("&rdquo;", "\"");

        Matcher m = NUMERIC_ENTITY_RX.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String code = m.group(1);
            String repl = m.group(0);
            try {
                int cp = code.startsWith("x") || code.startsWith("X")
                        ? Integer.parseInt(code.substring(1), 16)
                        : Integer.parseInt(code, 10);
                if (Character.isValidCodePoint(cp) && cp >= 32 && cp != 127) {
                    repl = new String(Character.toChars(cp));
                }
            } catch (NumberFormatException ignored) {}
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static String unwrapRedirectUrl(String rawUrl) {
        if (rawUrl == null) return "";
        String u = rawUrl.trim();
        if (u.startsWith("//")) {
            u = "https:" + u;
        }
        try {
            if (u.contains("duckduckgo.com/l/")) {
                URI uri = URI.create(u);
                String q = uri.getRawQuery();
                if (q != null) {
                    for (String pair : q.split("&")) {
                        int eq = pair.indexOf('=');
                        if (eq > 0) {
                            String k = pair.substring(0, eq);
                            String v = pair.substring(eq + 1);
                            if ("uddg".equals(k)) {
                                return URLDecoder.decode(v, StandardCharsets.UTF_8);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return u;
    }

    private static String capHtml(String html) {
        if (html == null) return "";
        return html.length() > MAX_HTML_INPUT_CHARS ? html.substring(0, MAX_HTML_INPUT_CHARS) : html;
    }

    private static boolean isValidResearchUrl(String url) {
        if (url == null || url.isBlank()) return false;
        String low = url.toLowerCase(Locale.ROOT);
        if (!low.startsWith("http://") && !low.startsWith("https://")) return false;
        if (low.contains("duckduckgo.com/y.js") || low.contains("duckduckgo.com/l/")
                || low.contains("://duckduckgo.com")) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) return false;
        String hLow = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(hLow) || hLow.endsWith(".local") || hLow.endsWith(".localhost")) {
            return false;
        }
        if (isLiteralPrivateIp(hLow)) {
            return false;
        }
        String path = uri.getPath();
        String pathLow = (path == null ? "" : path).toLowerCase(Locale.ROOT);
        return !(pathLow.endsWith(".pdf") || pathLow.endsWith(".zip") || pathLow.endsWith(".exe")
                || pathLow.endsWith(".png") || pathLow.endsWith(".jpg") || pathLow.endsWith(".jpeg")
                || pathLow.endsWith(".gif") || pathLow.endsWith(".mp4"));
    }

    private static boolean isLiteralPrivateIp(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        // Only check numeric IP literals to avoid DNS lookups during HTML parsing.
        boolean looksV4 = h.matches("\\d{1,3}(?:\\.\\d{1,3}){3}");
        boolean looksV6 = h.indexOf(':') >= 0;
        if (!looksV4 && !looksV6) return false;
        try {
            InetAddress addr = InetAddress.getByName(h);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress()
                    || addr.isLinkLocalAddress() || addr.isAnyLocalAddress()
                    || addr.isMulticastAddress();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean looksLikeChallengePage(String body) {
        if (body == null || body.isBlank()) return false;
        String low = body.toLowerCase(Locale.ROOT);
        return low.contains("anomaly.js")
                || low.contains("cf-challenge")
                || low.contains("just a moment...")
                || low.contains("verify you are human");
    }

    private static String domainOf(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host != null && !host.isBlank()) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (Throwable ignored) {}
        return url;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String safeMsg(Throwable t) {
        if (t == null) return "unknown error";
        String m = t.getMessage();
        return (m == null || m.isBlank()) ? t.getClass().getSimpleName() : m.trim();
    }

    private static void emit(Consumer<String> onProgress, String message) {
        if (onProgress != null && message != null) {
            try {
                onProgress.accept(message);
            } catch (Throwable ignored) {}
        }
    }
}
