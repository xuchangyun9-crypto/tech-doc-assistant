package com.tech.agent.crawler;

public class CrawlTask {
    private final String url;
    private final int depth;
    private final String siteName;
    private final java.util.List<String> allowedDomains;
    private final int maxDepth;

    public CrawlTask(String url, int depth, String siteName, java.util.List<String> allowedDomains, int maxDepth) {
        this.url = url;
        this.depth = depth;
        this.siteName = siteName;
        this.allowedDomains = allowedDomains;
        this.maxDepth = maxDepth;
    }

    public String getUrl() {
        return url;
    }

    public int getDepth() {
        return depth;
    }

    public String getSiteName() {
        return siteName;
    }

    public java.util.List<String> getAllowedDomains() {
        return allowedDomains;
    }

    public int getMaxDepth() {
        return maxDepth;
    }
}
