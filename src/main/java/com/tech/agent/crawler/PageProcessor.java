package com.tech.agent.crawler;

import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class PageProcessor {
    private static final Logger log = LoggerFactory.getLogger(PageProcessor.class);

    private static final List<String> MEDIA_EXTENSIONS = Arrays.asList(
            ".png", ".jpg", ".jpeg", ".gif", ".svg", ".mp4", ".mp3", ".avi", ".mov", ".wmv", ".pdf", ".zip", ".tar", ".gz"
    );

    private final FlexmarkHtmlConverter htmlConverter = FlexmarkHtmlConverter.builder().build();

    public ProcessedPage process(String html, String url, String siteName, List<String> allowedDomains, int currentDepth, int maxDepth) {
        Document doc = Jsoup.parse(html, url);

        boolean isSpa = isSpaPage(html, url);

        String title = extractTitle(doc);
        String mainContentHtml = extractMainContent(doc, html);
        String markdown = htmlConverter.convert(mainContentHtml);

        List<String> links = new ArrayList<>();
        if (currentDepth < maxDepth) {
            links = extractLinks(doc, url, allowedDomains, isSpa);
        }

        String cleanedUrl = url;

        return new ProcessedPage(title, markdown, cleanedUrl, siteName, links);
    }

    private boolean isSpaPage(String html, String url) {
        if (url != null && url.contains("#")) {
            return true;
        }
        if (html != null) {
            String lower = html.toLowerCase();
            boolean hasRouter = lower.contains("vue-router") || lower.contains("react-router")
                    || lower.contains("single-spa") || lower.contains("angular-router")
                    || lower.contains("createWebHashHistory") || lower.contains("createWebHistory");
            if (hasRouter) return true;
        }
        return false;
    }

    private String extractTitle(Document doc) {
        Element titleEl = doc.selectFirst("title");
        if (titleEl != null && titleEl.text().length() > 0) return titleEl.text();
        Element h1El = doc.selectFirst("h1");
        if (h1El != null) return h1El.text();
        Element metaTitle = doc.selectFirst("meta[property=og:title]");
        if (metaTitle != null) return metaTitle.attr("content");
        Element metaDesc = doc.selectFirst("meta[name=description]");
        if (metaDesc != null) {
            String desc = metaDesc.attr("content");
            if (desc.length() > 5) return desc.substring(0, Math.min(desc.length(), 60));
        }
        return "Untitled";
    }

    private String extractMainContent(Document doc, String rawHtml) {
        String[] selectors = {"article", "main", ".content", "#content", ".documentation", ".doc-content", ".main-content", "body"};
        for (String selector : selectors) {
            Element el = doc.selectFirst(selector);
            if (el != null && el.text().length() > 100) {
                return el.html();
            }
        }

        StringBuilder content = new StringBuilder();

        if (rawHtml != null) {
            extractScriptData(rawHtml, "window.__NUXT__", "\"text\"", content);
            extractScriptData(rawHtml, "window.__INITIAL_STATE__", "text", content);
            extractJsonScript(doc, "#__NEXT_DATA__", content);
            extractJsonScript(doc, "script[type='application/json']", content);
        }

        Element metaDesc = doc.selectFirst("meta[name=description]");
        if (metaDesc != null) {
            String desc = metaDesc.attr("content");
            if (desc != null && !desc.isEmpty()) {
                content.append("### Description\n\n").append(desc).append("\n\n");
            }
        }

        Element noscript = doc.selectFirst("noscript");
        if (noscript != null) {
            content.append("### Info\n\n").append(noscript.text()).append("\n\n");
        }

        Element bodyEl = doc.body();
        if (bodyEl != null && content.length() == 0) {
            String bodyText = bodyEl.text();
            if (bodyText != null && bodyText.length() > 10) {
                content.append(bodyText);
            } else {
                content.append(bodyEl.html());
            }
        }

        if (content.length() > 0) {
            return "<pre>" + content.toString() + "</pre>";
        }

        if (bodyEl != null) {
            return bodyEl.html();
        }
        return "";
    }

    private void extractScriptData(String html, String prefix, String field, StringBuilder content) {
        try {
            int idx = html.indexOf(prefix);
            if (idx >= 0) {
                int start = html.indexOf('{', idx);
                if (start >= 0) {
                    int end = findJsObjectEnd(html, start);
                    if (end > start) {
                        String data = html.substring(start, end + 1);
                        if (data.length() > 200 && data.length() < 50000) {
                            content.append("### Embedded Data\n\n```json\n").append(data).append("\n```\n\n");
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Failed to extract script data: {}", prefix);
        }
    }

    private void extractJsonScript(Document doc, String selector, StringBuilder content) {
        Elements scripts = doc.select(selector);
        for (Element script : scripts) {
            String data = script.data();
            if (data != null && data.length() > 200 && data.length() < 50000) {
                content.append("### Data\n\n```json\n").append(data).append("\n```\n\n");
            }
        }
    }

    private int findJsObjectEnd(String html, int start) {
        int depth = 0;
        boolean inString = false;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private List<String> extractLinks(Document doc, String baseUrl, List<String> allowedDomains, boolean isSpa) {
        List<String> links = new ArrayList<>();
        Elements anchorElements = doc.select("a[href]");

        try {
            URI baseUri = new URI(baseUrl);
            String baseHost = baseUri.getHost();

            Set<String> seenHashes = new HashSet<>();

            for (Element anchor : anchorElements) {
                String href = anchor.attr("href");
                if (href.isEmpty()) continue;

                if (isSpa && href.startsWith("#")) {
                    String baseNoHash = baseUrl.contains("#") ? baseUrl.substring(0, baseUrl.indexOf("#")) : baseUrl;
                    String hashKey = href;
                    if (href.contains("?id=")) {
                        hashKey = href.substring(0, href.indexOf("?id="));
                    }
                    if (href.contains("?")) {
                        String query = href.substring(href.indexOf('?'));
                        if (query.contains("id=")) {
                            hashKey = href.substring(0, href.indexOf('?'));
                        }
                    }
                    if (hashKey.equals("#") || hashKey.equals("#/") || hashKey.isEmpty()) continue;
                    if (seenHashes.contains(hashKey)) continue;
                    seenHashes.add(hashKey);

                    String fullUrl = baseNoHash + href;
                    if (!links.contains(fullUrl)) {
                        links.add(fullUrl);
                    }
                    continue;
                }

                String absHref = anchor.absUrl("href");
                if (absHref.isEmpty()) continue;

                try {
                    URI linkUri = new URI(absHref);
                    String linkHost = linkUri.getHost();

                    boolean domainAllowed = false;
                    if (allowedDomains != null && !allowedDomains.isEmpty()) {
                        for (String domain : allowedDomains) {
                            if (linkHost != null && (linkHost.equals(domain) || linkHost.endsWith("." + domain))) {
                                domainAllowed = true;
                                break;
                            }
                        }
                    } else {
                        domainAllowed = linkHost != null && linkHost.equals(baseHost);
                    }

                    if (!domainAllowed) continue;

                    String path = linkUri.getPath();
                    if (path == null) continue;

                    String lowerPath = path.toLowerCase();
                    boolean isMedia = false;
                    for (String ext : MEDIA_EXTENSIONS) {
                        if (lowerPath.endsWith(ext)) {
                            isMedia = true;
                            break;
                        }
                    }
                    if (isMedia) continue;

                    if (!links.contains(absHref)) {
                        links.add(absHref);
                    }
                } catch (Exception e) {
                }
            }
        } catch (Exception e) {
            log.warn("Failed to parse base URL: {}", baseUrl);
        }

        return links;
    }

    private String stripHashFragment(String url) {
        if (url == null) return "";
        int hashIdx = url.indexOf('#');
        return hashIdx >= 0 ? url.substring(0, hashIdx) : url;
    }

    public static class ProcessedPage {
        private final String title;
        private final String markdown;
        private final String url;
        private final String siteName;
        private final List<String> links;

        public ProcessedPage(String title, String markdown, String url, String siteName, List<String> links) {
            this.title = title;
            this.markdown = markdown;
            this.url = url;
            this.siteName = siteName;
            this.links = links;
        }

        public String getTitle() { return title; }
        public String getMarkdown() { return markdown; }
        public String getUrl() { return url; }
        public String getSiteName() { return siteName; }
        public List<String> getLinks() { return links; }
    }
}
